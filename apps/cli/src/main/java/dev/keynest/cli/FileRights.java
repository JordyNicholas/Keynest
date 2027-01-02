package dev.keynest.cli;

import java.io.IOException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryFlag;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.UserPrincipal;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Whether another ordinary account of this computer could change what a helper runs (ADR-0047 §6): the file, a folder
 * above it, or a link on the way to it. Administrators can change everything and don't count. On Linux and macOS this
 * goes by the ordinary permissions. On Linux an access list that lets someone write shows in them, on macOS it doesn't.
 */
final class FileRights implements RightsCheck {
  private static final int GROUP_WRITES = 0020;
  private static final int OTHERS_WRITE = 0002;
  /** In such a folder, as in /tmp, only a file's own owner can remove or replace it. */
  private static final int STICKY = 01000;
  /** What lets an account replace or remove what is in a folder, or take the folder over. */
  private static final Set<AclEntryPermission> TAKES_OVER = Collections
    .unmodifiableSet(EnumSet.of(AclEntryPermission.DELETE, AclEntryPermission.DELETE_CHILD,
      AclEntryPermission.WRITE_ACL, AclEntryPermission.WRITE_OWNER));
  /** The same and changing the content, which in a folder is adding files to it. */
  private static final Set<AclEntryPermission> CHANGES = Collections.unmodifiableSet(
    EnumSet.of(AclEntryPermission.DELETE, AclEntryPermission.DELETE_CHILD, AclEntryPermission.WRITE_ACL,
      AclEntryPermission.WRITE_OWNER, AclEntryPermission.WRITE_DATA, AclEntryPermission.APPEND_DATA));

  /**
   * Whoever owns the file, as an entry of its access list (S-1-3-4). No account of the computer or of a domain has this
   * name, because theirs has the computer or the domain before the backslash. In another language Windows calls it
   * something else, and it is then refused as an account that isn't known.
   */
  private static final String ITS_OWNER = "\\OWNER RIGHTS";

  private final boolean windows;
  private final boolean mac;
  private final String me;
  private final Set<UserPrincipal> trusted;
  /** Looked at already and found right, strictly or not. */
  private final Map<Path, Boolean> fine = new HashMap<>();

  private FileRights(boolean windows, boolean mac, String me, Set<UserPrincipal> trusted) {
    this.windows = windows;
    this.mac = mac;
    this.me = me;
    this.trusted = trusted;
  }

  static FileRights of(Host host) throws RunFailure {
    String me = ProcessHandle.current().info().user().orElse(System.getProperty("user.name"));
    boolean mac = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("mac");
    return new FileRights(host.windows(), mac, me, host.windows() ? trusted(host, me) : Set.of());
  }

  /** This account, and every one that may change the folder of Windows itself: those are its administrators. */
  private static Set<UserPrincipal> trusted(Host host, String me) throws RunFailure {
    try {
      Set<UserPrincipal> trusted = new HashSet<>();
      trusted.add(FileSystems.getDefault().getUserPrincipalLookupService().lookupPrincipalByName(me));
      var view = Files.getFileAttributeView(Path.of(String.valueOf(host.variable("SystemRoot"))),
        AclFileAttributeView.class);
      trusted.add(view.getOwner());
      for (AclEntry entry : view.getAcl())
        if (entry.type() == AclEntryType.ALLOW && !entry.flags().contains(AclEntryFlag.INHERIT_ONLY)
          && entry.permissions().contains(AclEntryPermission.WRITE_DATA))
          trusted.add(entry.principal());
      return trusted;
    } catch (IOException | RuntimeException unknown) {
      throw new RunFailure(
        "can't find out which accounts of this computer are administrators, so nothing can be checked");
    }
  }

  @Override
  public void check(Path path, String what, boolean alone) throws RunFailure {
    try {
      Path full = path.toAbsolutePath();
      Set<Path> places = new LinkedHashSet<>();
      collect(full, places);
      collect(full.toRealPath(), places);
      Set<Path> strict = new HashSet<>(List.of(full, full.toRealPath()));
      if (alone)
        for (Path one : Set.copyOf(strict))
          if (one.getParent() != null)
            strict.add(one.getParent());
      for (Path place : places)
        if (!Boolean.TRUE.equals(fine.get(place)) && !(fine.containsKey(place) && !strict.contains(place))) {
          String who = windows ? windows(place, strict.contains(place)) : unix(place, strict.contains(place));
          if (who != null)
            throw new RunFailure(who + " can change " + what + (place.equals(full) ? "" : ", because of " + place)
              + ". Only you and administrators may. "
              + (windows
                ? "Move it into a folder of your own under " + System.getProperty("user.home")
                : "Move it into a folder of your own, or take the right away with chmod go-w"));
          fine.put(place, strict.contains(place));
        }
    } catch (IOException | InvalidPathException | SecurityException unreadable) {
      throw new RunFailure("can't find out who can change " + what);
    }
  }

  /** The path, every folder above it, and the same for each link among them. */
  private static void collect(Path path, Set<Path> places) throws IOException {
    for (Path place = path; place != null; place = place.getParent())
      if (places.add(place) && Files.isSymbolicLink(place))
        collect(place.resolveSibling(Files.readSymbolicLink(place)).toAbsolutePath(), places);
  }

  /** Who besides its owner and the administrator can change it, or {@code null}. */
  private String unix(Path place, boolean strict) throws IOException {
    var attributes = Files.readAttributes(place, "unix:mode,uid,gid,owner", LinkOption.NOFOLLOW_LINKS);
    int mode = (int) attributes.get("mode");
    int group = (int) attributes.get("gid");
    String owner = ((UserPrincipal) attributes.get("owner")).getName();
    if ((int) attributes.get("uid") != 0 && !owner.equals(me))
      return "the account " + owner;
    // A link's own rights mean nothing. Who owns it decides where it leads, when its folder lets others add files.
    if (Files.isSymbolicLink(place))
      return null;
    // On macOS the groups 0, wheel, and 80, admin, are administrators. On Linux an access list can hide behind group 0.
    boolean groupWrites = (mode & GROUP_WRITES) != 0 && !(mac && (group == 0 || group == 80));
    if (!groupWrites && (mode & OTHERS_WRITE) == 0 || !strict && (mode & STICKY) != 0)
      return null;
    return "another account";
  }

  private String windows(Path place, boolean strict) throws IOException {
    var view = Files.getFileAttributeView(place, AclFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
    // Before the list, because an entry of it can speak of the owner.
    if (!trusted.contains(view.getOwner()))
      return "the account " + view.getOwner().getName();
    List<AclEntry> entries = view.getAcl();
    // Java gives an empty list also for a file without one, which everybody may change.
    if (entries.isEmpty())
      return "every account";
    for (AclEntry entry : entries)
      if (entry.type() == AclEntryType.ALLOW && !entry.flags().contains(AclEntryFlag.INHERIT_ONLY)
        && !trusted.contains(entry.principal()) && !entry.principal().getName().equals(ITS_OWNER)
        && !Collections.disjoint(entry.permissions(), strict ? CHANGES : TAKES_OVER))
        return "the account " + entry.principal().getName();
    return null;
  }
}
