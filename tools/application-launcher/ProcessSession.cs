using System;
using System.ComponentModel;
using System.Diagnostics;
using System.Runtime.InteropServices;
using System.Security.Principal;

public static class ProcessSession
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
        public BasicLimits Basic;
        public ulong ReadOperations, WriteOperations, OtherOperations, ReadBytes, WriteBytes, OtherBytes;
        public UIntPtr ProcessMemoryLimit, JobMemoryLimit, PeakProcessMemory, PeakJobMemory;
    }
    [DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    private static extern IntPtr CreateJobObject(IntPtr attributes, string name);
    [DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    private static extern IntPtr OpenJobObject(uint access, bool inherit, string name);
    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern bool SetInformationJobObject(IntPtr job, int kind, ref ExtendedLimits limits, int size);
    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern bool AssignProcessToJobObject(IntPtr job, IntPtr process);
    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern bool IsProcessInJob(IntPtr process, IntPtr job, out bool member);
    [DllImport("kernel32.dll")]
    private static extern bool CloseHandle(IntPtr handle);

    internal static string Name {
        get { return @"Global\CreatorContentHub.Processes." + WindowsIdentity.GetCurrent().User.Value; }
    }

    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern bool TerminateJobObject(IntPtr job, uint exitCode);

    private static IntPtr ownedJob;

    internal static bool Enter()
    {
        IntPtr job = CreateJobObject(IntPtr.Zero, Name);
        int error = Marshal.GetLastWin32Error();
        if (job == IntPtr.Zero) throw new Win32Exception(error);
        if (error == 183) { CloseHandle(job); return false; }
        var limits = new ExtendedLimits();
        limits.Basic.LimitFlags = 0x2000; // JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE, no breakaway
        if (!SetInformationJobObject(job, 9, ref limits, Marshal.SizeOf(limits)))
        {
            error = Marshal.GetLastWin32Error();
            CloseHandle(job);
            throw new Win32Exception(error);
        }
        // The desktop owner and its shell-launched browser stay outside the service tree.
        ownedJob = job;
        return true;
    }

    internal static void Attach(Process supervisor)
    {
        if (!AssignProcessToJobObject(ownedJob, supervisor.Handle))
            throw new Win32Exception(Marshal.GetLastWin32Error());
    }

    internal static void StopNow()
    {
        if (!TerminateJobObject(ownedJob, 4)) throw new Win32Exception(Marshal.GetLastWin32Error());
    }

    internal static void Release()
    {
        if (ownedJob != IntPtr.Zero) { CloseHandle(ownedJob); ownedJob = IntPtr.Zero; }
    }

    public static bool Contains(Process process)
    {
        IntPtr job = OpenJobObject(4, false, Name); // JOB_OBJECT_QUERY
        if (job == IntPtr.Zero) throw new Win32Exception(Marshal.GetLastWin32Error());
        try {
            bool member;
            if (!IsProcessInJob(process.Handle, job, out member)) throw new Win32Exception(Marshal.GetLastWin32Error());
            return member;
        } finally { CloseHandle(job); }
    }
}
