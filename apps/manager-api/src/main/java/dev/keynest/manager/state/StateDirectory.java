package dev.keynest.manager.state;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.util.Arrays;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The Keynest state directory (ADR-0025 §2, accepted through ADR-0026): one checked, owner-only location for security
 * state that must not live in the database.
 *
 * <p>
 * Opening it runs the startup checks in order and fails with a {@link StateDirectoryException} that names the failed
 * check: the directory exists or can be created at a default location; it is a real directory on a POSIX file system;
 * it is owned by the API's user; it has no group or other permissions; and no other process holds {@code state.lock}.
 * The lock is held until {@link #close()}, and the operating system releases it when the process dies. File locks
 * belong to the whole process, so the same directory is also claimed in a process-wide set before its lock file is
 * opened: a second open in the same JVM is refused without touching the first one's lock.
 *
 * <p>
 * Files are replaced atomically: a temporary file is written and synced, renamed over the target, and then the
 * directory is synced. Nothing here logs file contents.
 */
public final class StateDirectory implements AutoCloseable {

  public static final String LOCK_FILE = "state.lock";
  private static final Set<PosixFilePermission> OWNER_DIRECTORY = PosixFilePermissions.fromString("rwx------");
  private static final Set<PosixFilePermission> OWNER_FILE = PosixFilePermissions.fromString("rw-------");
  private static final Set<PosixFilePermission> GROUP_OR_OTHER = EnumSet.of(PosixFilePermission.GROUP_READ,
    PosixFilePermission.GROUP_WRITE, PosixFilePermission.GROUP_EXECUTE, PosixFilePermission.OTHERS_READ,
    PosixFilePermission.OTHERS_WRITE, PosixFilePermission.OTHERS_EXECUTE);
  private static final Pattern NAME = Pattern.compile("[a-z0-9][a-z0-9._-]{0,63}");
  private static final String TEMPORARY_SUFFIX = ".part";
  /** Real paths of the directories this process holds open; guarded by itself. */
  private static final Set<Path> HELD = new HashSet<>();

  private final Path root;
  private final boolean temporary;
  private final FileChannel lockChannel;
  private final FileLock lock;
  private final Object closeLock = new Object();
  private final Set<Path> cleaned = new HashSet<>();
  private boolean closed;

  private StateDirectory(Path root, boolean temporary, FileChannel lockChannel, FileLock lock) {
    this.root = root;
    this.temporary = temporary;
    this.lockChannel = lockChannel;
    this.lock = lock;
  }

  /** Runs the startup checks and takes the single-writer lock. */
  public static StateDirectory open(StateDirectoryLocation location) {
    Path root;
    boolean temporary = location.temporary();
    try {
      root = temporary ? createTemporary() : prepare(location.path(), location.mayCreate());
    } catch (IOException e) {
      throw new StateDirectoryException("state directory refused: it cannot be created or read", e);
    }
    try {
      checkOwnerOnly(root);
      checkOwnedByThisProcess(root);
      return lock(root, temporary);
    } catch (RuntimeException e) {
      if (temporary)
        deleteQuietly(root);
      throw e;
    }
  }

  private static Path createTemporary() throws IOException {
    requirePosix(Path.of(System.getProperty("java.io.tmpdir")));
    // Files.createTempDirectory uses an unpredictable name and owner-only permissions on POSIX file systems.
    return Files.createTempDirectory("keynest-state-", posix(OWNER_DIRECTORY)).toRealPath();
  }

  private static Path prepare(Path path, boolean mayCreate) throws IOException {
    if (Files.isSymbolicLink(path))
      throw new StateDirectoryException("state directory refused: it is a symbolic link");
    if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
      if (!mayCreate)
        throw new StateDirectoryException("state directory refused: it does not exist; create it with mode 0700");
      Path parent = path.getParent();
      if (parent != null) {
        requirePosix(existingAncestor(parent));
        Files.createDirectories(parent, posix(OWNER_DIRECTORY));
      }
      try {
        Files.createDirectory(path, posix(OWNER_DIRECTORY));
        if (parent != null)
          syncDirectory(parent);
      } catch (FileAlreadyExistsException e) {
        // Created concurrently; the checks below decide whether it is acceptable.
      }
    }
    if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS))
      throw new StateDirectoryException("state directory refused: it is not a directory");
    requirePosix(path);
    return path.toRealPath();
  }

  private static Path existingAncestor(Path path) {
    Path current = path;
    while (current != null && !Files.exists(current))
      current = current.getParent();
    return current == null ? path.getRoot() : current;
  }

  private static void requirePosix(Path path) {
    if (path == null || Files.getFileAttributeView(path, PosixFileAttributeView.class) == null)
      throw new StateDirectoryException("state directory refused: the file system does not support POSIX permissions");
  }

  private static void checkOwnerOnly(Path directory) {
    Set<PosixFilePermission> permissions = attributes(directory).permissions();
    if (permissions.stream().anyMatch(GROUP_OR_OTHER::contains))
      throw new StateDirectoryException(
        "state directory refused: it has group or other permissions; set its mode to 0700");
  }

  /** Compares the directory's owner with the owner of a file this process creates in it. */
  private static void checkOwnedByThisProcess(Path directory) {
    UserPrincipal owner = attributes(directory).owner();
    Path probe = null;
    try {
      probe = Files.createTempFile(directory, ".owner-probe-", TEMPORARY_SUFFIX, posix(OWNER_FILE));
      UserPrincipal self = Files.getOwner(probe, LinkOption.NOFOLLOW_LINKS);
      if (!self.equals(owner))
        throw new StateDirectoryException("state directory refused: it is not owned by the API's user");
    } catch (IOException e) {
      throw new StateDirectoryException("state directory refused: the API's user cannot write to it", e);
    } finally {
      if (probe != null)
        deleteQuietly(probe);
    }
  }

  private static StateDirectory lock(Path root, boolean temporary) {
    synchronized (HELD) {
      // Closing a second channel on the same file would release this process's lock, so never open one.
      if (!HELD.add(root))
        throw new StateDirectoryException(
          "state directory refused: another Keynest instance holds its lock; stop it before starting this one");
    }
    FileChannel channel = null;
    try {
      channel = FileChannel.open(root.resolve(LOCK_FILE),
        Set.of(StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS), posix(OWNER_FILE));
      FileLock lock;
      try {
        lock = channel.tryLock();
      } catch (OverlappingFileLockException e) {
        lock = null;
      }
      if (lock == null)
        throw new StateDirectoryException(
          "state directory refused: another Keynest instance holds its lock; stop it before starting this one");
      StateDirectory directory = new StateDirectory(root, temporary, channel, lock);
      directory.removeLeftovers(root);
      return directory;
    } catch (IOException e) {
      closeQuietly(channel);
      release(root);
      throw new StateDirectoryException("state directory refused: its lock file cannot be opened", e);
    } catch (RuntimeException e) {
      closeQuietly(channel);
      release(root);
      throw e;
    }
  }

  private static void release(Path root) {
    synchronized (HELD) {
      HELD.remove(root);
    }
  }

  /**
   * Deletes temporary files that an interrupted write left in {@code directory}, once per directory and before any
   * write there. They are only ever written while the lock is held, so none belongs to a live writer.
   */
  private void removeLeftovers(Path directory) {
    synchronized (cleaned) {
      if (!cleaned.add(directory))
        return;
    }
    try (Stream<Path> entries = Files.list(directory)) {
      entries.filter(StateDirectory::isLeftover).forEach(StateDirectory::deleteQuietly);
    } catch (IOException e) {
      throw new StateDirectoryException("state directory refused: its contents cannot be listed", e);
    }
  }

  private static boolean isLeftover(Path entry) {
    Path fileName = entry.getFileName();
    if (fileName == null)
      return false;
    String name = fileName.toString();
    return name.startsWith(".") && name.endsWith(TEMPORARY_SUFFIX)
      && Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS);
  }

  /** The directory's real path. */
  public Path path() {
    return root;
  }

  /** True when this is a temporary directory for an in-memory database, removed at {@link #close()}. */
  public boolean temporary() {
    return temporary;
  }

  /**
   * Returns the named subdirectory, creating it with mode {@code 0700} when missing. An existing one must be a real
   * directory with no group or other permissions.
   */
  public Path subdirectory(String name) {
    return subdirectory(root, name);
  }

  /**
   * Returns the named directory inside {@code parent}, a directory this object returned, with the same rules as
   * {@link #subdirectory(String)}.
   */
  public Path subdirectory(Path parent, String name) {
    requireOpen();
    if (!parent.equals(root))
      requireInside(parent);
    Path directory = child(parent, name);
    try {
      if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) {
        try {
          Files.createDirectory(directory, posix(OWNER_DIRECTORY));
          // Without this a power loss could drop the new directory, and the first file written in it.
          syncDirectory(parent);
        } catch (FileAlreadyExistsException e) {
          // Checked below.
        }
      }
    } catch (IOException e) {
      throw new StateDirectoryException("state directory refused: " + name + " cannot be created", e);
    }
    if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS))
      throw new StateDirectoryException("state directory refused: " + name + " is not a directory");
    Set<PosixFilePermission> permissions = attributes(directory).permissions();
    if (permissions.stream().anyMatch(GROUP_OR_OTHER::contains))
      throw new StateDirectoryException("state directory refused: " + name + " has group or other permissions");
    removeLeftovers(directory);
    return directory;
  }

  /**
   * Reads a state file of at most {@code maxBytes} bytes. Returns {@code null} when it does not exist. The file must be a
   * regular file, not a link, with no group or other permissions.
   */
  public byte[] read(Path file, int maxBytes) {
    requireOpen();
    requireInside(file);
    if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS))
      return null;
    PosixFileAttributes attributes = attributes(file);
    if (!attributes.isRegularFile())
      throw new StateDirectoryException("state file refused: " + root.relativize(file) + " is not a regular file");
    if (attributes.permissions().stream().anyMatch(GROUP_OR_OTHER::contains))
      throw new StateDirectoryException(
        "state file refused: " + root.relativize(file) + " has group or other permissions; set its mode to 0600");
    if (attributes.size() > maxBytes)
      throw new StateDirectoryException("state file refused: " + root.relativize(file) + " is too large");
    try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
      long size = channel.size();
      if (size > maxBytes)
        throw new StateDirectoryException("state file refused: " + root.relativize(file) + " is too large");
      ByteBuffer buffer = ByteBuffer.allocate((int) size + 1);
      while (buffer.hasRemaining() && channel.read(buffer) >= 0) {
        // Reads until the end of the file, or one byte past the size seen above.
      }
      if (buffer.position() > size) {
        Arrays.fill(buffer.array(), (byte) 0);
        throw new StateDirectoryException("state file refused: " + root.relativize(file) + " changed while reading");
      }
      byte[] content = new byte[buffer.position()];
      buffer.flip().get(content);
      Arrays.fill(buffer.array(), (byte) 0);
      return content;
    } catch (NoSuchFileException e) {
      return null;
    } catch (IOException e) {
      throw new StateDirectoryException("state file refused: " + root.relativize(file) + " cannot be read", e);
    }
  }

  /**
   * Replaces {@code file} atomically with {@code content}, mode {@code 0600}: write a temporary file in the same
   * directory, sync it, rename it over the target, then sync the directory. A failure leaves the old file in place.
   */
  public void writeAtomically(Path file, byte[] content) {
    requireOpen();
    requireInside(file);
    Path directory = file.getParent();
    if (directory == null)
      throw new IllegalArgumentException("not a state file");
    Path temporaryFile = null;
    try {
      temporaryFile = Files.createTempFile(directory, "." + file.getFileName() + "-", TEMPORARY_SUFFIX,
        posix(OWNER_FILE));
      try (FileChannel channel = FileChannel.open(temporaryFile, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
        ByteBuffer buffer = ByteBuffer.wrap(content);
        while (buffer.hasRemaining())
          channel.write(buffer);
        channel.force(true);
      }
      Files.move(temporaryFile, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
      temporaryFile = null;
      syncDirectory(directory);
    } catch (AtomicMoveNotSupportedException e) {
      throw new StateDirectoryException("state file refused: the file system cannot replace files atomically", e);
    } catch (IOException e) {
      throw new StateDirectoryException("state file refused: " + root.relativize(file) + " cannot be written", e);
    } finally {
      if (temporaryFile != null)
        deleteQuietly(temporaryFile);
    }
  }

  /**
   * Appends {@code content} to {@code file} and syncs it, for append-only logs. A missing file is created with mode
   * {@code 0600}, and its directory is synced too. An existing file must be a regular file, not a link, with no group or
   * other permissions, and exactly {@code expectedSize} bytes long, so an append never lands after bytes this process
   * did not write. Returns the new size.
   *
   * <p>
   * An append is not atomic. When writing or syncing the file fails, this cuts it back to {@code expectedSize} on a
   * best-effort basis before it throws (a new file may stay, empty); a refusal before writing (a changed size, open
   * permissions) touches nothing. A caller that sees a failure treats the end of the file as unknown until it reads
   * the file again.
   */
  public long append(Path file, long expectedSize, byte[] content) {
    requireOpen();
    requireInside(file);
    Path directory = file.getParent();
    if (directory == null)
      throw new IllegalArgumentException("not a state file");
    boolean created = false;
    try {
      if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
        if (expectedSize != 0)
          throw new StateDirectoryException("state file refused: " + root.relativize(file) + " is missing");
        try {
          Files.createFile(file, posix(OWNER_FILE));
          created = true;
        } catch (FileAlreadyExistsException e) {
          // Checked below.
        }
      }
      checkStateFile(file);
      try (FileChannel channel = FileChannel.open(file, Set.of(StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS))) {
        long size = channel.size();
        if (size != expectedSize)
          throw new StateDirectoryException("state file refused: " + root.relativize(file) + " changed unexpectedly");
        ByteBuffer buffer = ByteBuffer.wrap(content);
        long position = size;
        try {
          while (buffer.hasRemaining())
            position += channel.write(buffer, position);
          channel.force(true);
        } catch (IOException e) {
          cutBack(channel, size, e);
          throw e;
        }
        if (created)
          syncDirectory(directory);
        return position;
      }
    } catch (IOException e) {
      throw new StateDirectoryException("state file refused: " + root.relativize(file) + " cannot be appended to", e);
    }
  }

  /**
   * Cuts {@code file} from exactly {@code currentSize} bytes to {@code size} bytes and syncs it, to drop an incomplete
   * final record of an append-only log that the caller has read. A file of any other size is refused untouched, so bytes
   * the caller has not seen are never removed. The file must be a regular file, not a link, with no group or other
   * permissions.
   */
  public void truncate(Path file, long currentSize, long size) {
    requireOpen();
    requireInside(file);
    if (size < 0 || size > currentSize)
      throw new IllegalArgumentException("bad size");
    checkStateFile(file);
    try (FileChannel channel = FileChannel.open(file, Set.of(StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS))) {
      if (channel.size() != currentSize)
        throw new StateDirectoryException("state file refused: " + root.relativize(file) + " changed unexpectedly");
      channel.truncate(size);
      channel.force(true);
    } catch (IOException e) {
      throw new StateDirectoryException("state file refused: " + root.relativize(file) + " cannot be truncated", e);
    }
  }

  private static void cutBack(FileChannel channel, long size, IOException failure) {
    try {
      channel.truncate(size);
      channel.force(true);
    } catch (IOException e) {
      failure.addSuppressed(e);
    }
  }

  private void checkStateFile(Path file) {
    PosixFileAttributes attributes = attributes(file);
    if (!attributes.isRegularFile())
      throw new StateDirectoryException("state file refused: " + root.relativize(file) + " is not a regular file");
    if (attributes.permissions().stream().anyMatch(GROUP_OR_OTHER::contains))
      throw new StateDirectoryException(
        "state file refused: " + root.relativize(file) + " has group or other permissions; set its mode to 0600");
  }

  /** Deletes {@code file} if it exists, then syncs its directory. A directory is never deleted. */
  public void delete(Path file) {
    requireOpen();
    requireInside(file);
    Path directory = file.getParent();
    if (directory == null || Files.isDirectory(file, LinkOption.NOFOLLOW_LINKS))
      throw new IllegalArgumentException("not a state file");
    try {
      if (Files.deleteIfExists(file))
        syncDirectory(directory);
    } catch (IOException e) {
      throw new StateDirectoryException("state file refused: " + root.relativize(file) + " cannot be deleted", e);
    }
  }

  /** The names of the regular files in {@code directory}, a directory this object returned, sorted. */
  public List<String> fileNames(Path directory) {
    requireOpen();
    if (!directory.equals(root))
      requireInside(directory);
    try (Stream<Path> entries = Files.list(directory)) {
      return entries.filter(entry -> Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS) && !isLeftover(entry))
        .map(entry -> String.valueOf(entry.getFileName())).sorted().toList();
    } catch (IOException e) {
      throw new StateDirectoryException("state directory refused: its contents cannot be listed", e);
    }
  }

  private static void syncDirectory(Path directory) throws IOException {
    try (FileChannel channel = FileChannel.open(directory, StandardOpenOption.READ)) {
      channel.force(true);
    }
  }

  /** Releases the lock. A temporary directory is removed on a best-effort basis. */
  @Override
  public void close() {
    synchronized (closeLock) {
      if (closed)
        return;
      closed = true;
    }
    try {
      lock.release();
    } catch (IOException e) {
      // The lock goes with the channel below.
    }
    closeQuietly(lockChannel);
    release(root);
    if (temporary)
      deleteQuietly(root);
  }

  private void requireOpen() {
    synchronized (closeLock) {
      if (closed)
        throw new IllegalStateException("state directory is closed");
    }
  }

  private void requireInside(Path file) {
    Path normalized = file.toAbsolutePath().normalize();
    if (!normalized.startsWith(root) || normalized.equals(root) || !normalized.equals(file))
      throw new IllegalArgumentException("not a state file");
  }

  private static Path child(Path parent, String name) {
    if (!NAME.matcher(name).matches())
      throw new IllegalArgumentException("not a state directory name");
    return parent.resolve(name);
  }

  private static PosixFileAttributes attributes(Path path) {
    try {
      return Files.readAttributes(path, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
    } catch (UnsupportedOperationException e) {
      throw new StateDirectoryException("state directory refused: the file system does not support POSIX permissions");
    } catch (IOException e) {
      throw new StateDirectoryException("state directory refused: its attributes cannot be read", e);
    }
  }

  private static FileAttribute<Set<PosixFilePermission>> posix(Set<PosixFilePermission> permissions) {
    return PosixFilePermissions.asFileAttribute(permissions);
  }

  private static void closeQuietly(FileChannel channel) {
    if (channel == null)
      return;
    try {
      channel.close();
    } catch (IOException e) {
      // Nothing to recover.
    }
  }

  private static void deleteQuietly(Path path) {
    try (Stream<Path> paths = Files.walk(path)) {
      paths.sorted(Comparator.reverseOrder()).forEach(entry -> {
        try {
          Files.deleteIfExists(entry);
        } catch (IOException e) {
          // Best effort.
        }
      });
    } catch (IOException | RuntimeException e) {
      // Best effort.
    }
  }
}
