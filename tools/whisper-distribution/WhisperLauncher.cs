using System;
using System.ComponentModel;
using System.IO;
using System.Runtime.InteropServices;

internal static class WhisperLauncher
{
    [StructLayout(LayoutKind.Sequential)]
    private struct BasicLimits
    {
        public long PerProcessUserTimeLimit, PerJobUserTimeLimit;
        public uint LimitFlags;
        public UIntPtr MinimumWorkingSetSize, MaximumWorkingSetSize;
        public uint ActiveProcessLimit;
        public UIntPtr Affinity;
        public uint PriorityClass, SchedulingClass;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct ExtendedLimits
    {
        public BasicLimits BasicLimitInformation;
        public ulong ReadOperations, WriteOperations, OtherOperations;
        public ulong ReadBytes, WriteBytes, OtherBytes;
        public UIntPtr ProcessMemoryLimit, JobMemoryLimit, PeakProcessMemory, PeakJobMemory;
    }

    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern IntPtr CreateJobObject(IntPtr attributes, IntPtr name);
    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern bool SetInformationJobObject(IntPtr job, int kind, ref ExtendedLimits limits, uint length);
    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern bool AssignProcessToJobObject(IntPtr job, IntPtr process);
    [DllImport("kernel32.dll")]
    private static extern IntPtr GetCurrentProcess();
    [DllImport("kernel32.dll")]
    private static extern bool CloseHandle(IntPtr handle);
    [DllImport("python311.dll", CallingConvention = CallingConvention.Cdecl)]
    private static extern int Py_Main(int argc, IntPtr argv);

    private static void ContainDescendants()
    {
        const int extendedLimitInformation = 9;
        const uint killOnJobClose = 0x2000;
        var limits = new ExtendedLimits();
        limits.BasicLimitInformation.LimitFlags = killOnJobClose;
        IntPtr job = CreateJobObject(IntPtr.Zero, IntPtr.Zero);
        if (job == IntPtr.Zero)
            throw new Win32Exception(Marshal.GetLastWin32Error());
        if (!SetInformationJobObject(job, extendedLimitInformation, ref limits, (uint)Marshal.SizeOf(limits))
            || !AssignProcessToJobObject(job, GetCurrentProcess()))
        {
            int error = Marshal.GetLastWin32Error();
            CloseHandle(job);
            throw new Win32Exception(error);
        }
        // The non-inheritable handle closes when this process exits, including forced cancellation.
    }

    private static int Main(string[] args)
    {
        string root = AppDomain.CurrentDomain.BaseDirectory;
        string[] pythonArgs = new string[args.Length + 4];
        pythonArgs[0] = Path.Combine(root, "python.exe");
        pythonArgs[1] = "-I";
        pythonArgs[2] = "-B";
        pythonArgs[3] = Path.Combine(root, "whisper-entry.py");
        Array.Copy(args, 0, pythonArgs, 4, args.Length);

        IntPtr argv = Marshal.AllocHGlobal((pythonArgs.Length + 1) * IntPtr.Size);
        var strings = new IntPtr[pythonArgs.Length];
        try
        {
            ContainDescendants();
            for (int i = 0; i < pythonArgs.Length; i++)
            {
                strings[i] = Marshal.StringToHGlobalUni(pythonArgs[i]);
                Marshal.WriteIntPtr(argv, i * IntPtr.Size, strings[i]);
            }
            Marshal.WriteIntPtr(argv, strings.Length * IntPtr.Size, IntPtr.Zero);
            return Py_Main(strings.Length, argv);
        }
        catch (Exception error)
        {
            Console.Error.WriteLine(error.Message);
            return 1;
        }
        finally
        {
            foreach (IntPtr value in strings)
                if (value != IntPtr.Zero) Marshal.FreeHGlobal(value);
            Marshal.FreeHGlobal(argv);
        }
    }
}
