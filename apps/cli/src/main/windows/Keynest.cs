// keynest.exe (ADR-0043 §7): starts Keynest with the Java beside it, passes every argument on unchanged and ends with the
// command's exit code. jpackage's own launcher drops empty arguments, quotes and the backslash at the end of a folder.
// scripts/build_cli.py fills in the two @ words and builds this with the C# compiler that is part of Windows (C# 5).
using System;
using System.ComponentModel;
using System.Diagnostics;
using System.IO;
using System.Reflection;
using System.Runtime.InteropServices;
using System.Text;

[assembly: AssemblyTitle("keynest")]
[assembly: AssemblyProduct("Keynest")]
[assembly: AssemblyVersion("@VERSION@")]

static class Keynest {
  const int Failed = 125;

  static int Main(string[] arguments) {
    // Ctrl+C reaches Java and the command too. They decide what happens, and this waits for their exit code.
    Console.CancelKeyPress += delegate(object sender, ConsoleCancelEventArgs pressed) { pressed.Cancel = true; };
    var line = new StringBuilder("@JAVA@");
    foreach (string argument in arguments) {
      if (!CanPass(argument)) {
        Console.Error.WriteLine(
          "keynest: an argument has a character that this system's language can't pass on, so nothing was started");
        return Failed;
      }
      Quote(line.Append(' '), argument);
    }
    string folder = Path.GetDirectoryName(Assembly.GetExecutingAssembly().Location);
    var start = new ProcessStartInfo(Path.Combine(folder, @"runtime\bin\java.exe"), line.ToString());
    start.UseShellExecute = false;
    IntPtr job = EndTogether();
    try {
      using (Process java = Process.Start(start)) {
        java.WaitForExit();
        // What keynest run's command left running stays, as it would without keynest. What a helper's run left has a login
        // that was given for that run only, so it ends with the helper (ADR-0047).
        if (arguments.Length == 0 || arguments[0] != "helper")
          Limit(job, BreakawayOk);
        return java.ExitCode;
      }
    } catch (Win32Exception failure) {
      Console.Error.WriteLine("keynest: its own Java can't be started, so keep the files of its folder together. "
        + failure.Message);
      return Failed;
    }
  }

  // When something ends keynest.exe by force, Java and the command end with it. Otherwise Java could still start the
  // command after whoever asked for it gave up. Without a job, for lack of a right, only that is lost.
  static IntPtr EndTogether() {
    IntPtr job = CreateJobObject(IntPtr.Zero, null);
    Limit(job, KillOnJobClose | BreakawayOk);
    AssignProcessToJobObject(job, GetCurrentProcess());
    return job;
  }

  static void Limit(IntPtr job, uint flags) {
    var limits = new ExtendedLimits();
    limits.Flags = flags;
    SetInformationJobObject(job, ExtendedLimitInformation, ref limits, Marshal.SizeOf(typeof(ExtendedLimits)));
  }

  const int ExtendedLimitInformation = 9;
  const uint KillOnJobClose = 0x2000;
  // A program that the command starts on purpose outside every job still can be.
  const uint BreakawayOk = 0x800;

  // JOBOBJECT_EXTENDED_LIMIT_INFORMATION for 64-bit Windows, with the one field used here.
  [StructLayout(LayoutKind.Explicit, Size = 144)]
  struct ExtendedLimits {
    [FieldOffset(16)]
    public uint Flags;
  }

  [DllImport("kernel32.dll", CharSet = CharSet.Unicode)]
  static extern IntPtr CreateJobObject(IntPtr security, string name);

  [DllImport("kernel32.dll")]
  static extern bool SetInformationJobObject(IntPtr job, int kind, ref ExtendedLimits limits, int size);

  [DllImport("kernel32.dll")]
  static extern bool AssignProcessToJobObject(IntPtr job, IntPtr process);

  [DllImport("kernel32.dll")]
  static extern IntPtr GetCurrentProcess();

  // java.exe reads its arguments in the system's own encoding, where another character becomes a question mark.
  static bool CanPass(string argument) {
    return Encoding.Default.GetString(Encoding.Default.GetBytes(argument)) == argument;
  }

  // Always in quotes, so that java.exe never replaces * or ? with file names. A backslash counts only before a quote.
  static void Quote(StringBuilder line, string argument) {
    line.Append('"');
    int backslashes = 0;
    foreach (char c in argument) {
      if (c == '"')
        line.Append('\\', backslashes + 1);
      backslashes = c == '\\' ? backslashes + 1 : 0;
      line.Append(c);
    }
    line.Append('\\', backslashes).Append('"');
  }
}
