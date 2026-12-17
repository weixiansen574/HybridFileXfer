using System.ComponentModel;
using System.Diagnostics;
using System.Runtime.InteropServices;
using System.Text;
using Microsoft.Win32.SafeHandles;

namespace HybridFileXferLauncher;

/// <summary>
/// Win32 Job Object configured with {@code JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE}.
///
/// Guarantees at the Windows OS kernel level that the managed child {@code java.exe}
/// ({@code hfx-engine}) is 100% automatically terminated whenever this launcher closes
/// (console window close button, crash, Task Manager end-task, or normal disposal),
/// eliminating orphaned zombie JVMs and locked JAR handles.
/// </summary>
public sealed class ChildProcessJobObject : IDisposable
{
    private const int JobObjectExtendedLimitInformation = 9;
    private const uint JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE = 0x00002000;

    private IntPtr _jobHandle;

    public ChildProcessJobObject() : this(rejectProcesses: false)
    {
    }

    private ChildProcessJobObject(bool rejectProcesses)
    {
        var handle = CreateJobObjectW(IntPtr.Zero, null);
        if (handle == IntPtr.Zero)
        {
            throw new Win32Exception(Marshal.GetLastWin32Error(), "CreateJobObjectW failed");
        }

        try
        {
            var info = new JOBOBJECT_EXTENDED_LIMIT_INFORMATION
            {
                BasicLimitInformation = new JOBOBJECT_BASIC_LIMIT_INFORMATION
                {
                    LimitFlags = JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE | (rejectProcesses ? 0x00000008u : 0),
                    ActiveProcessLimit = 0
                }
            };

            var length = Marshal.SizeOf<JOBOBJECT_EXTENDED_LIMIT_INFORMATION>();
            var infoPtr = Marshal.AllocHGlobal(length);
            try
            {
                Marshal.StructureToPtr(info, infoPtr, false);
                if (!SetInformationJobObject(handle, JobObjectExtendedLimitInformation, infoPtr, (uint)length))
                {
                    throw new Win32Exception(
                        Marshal.GetLastWin32Error(),
                        "SetInformationJobObject(JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE) failed");
                }
            }
            finally
            {
                Marshal.FreeHGlobal(infoPtr);
            }

            _jobHandle = handle;
        }
        catch
        {
            CloseHandle(handle);
            throw;
        }
    }

    public bool IsActive => Volatile.Read(ref _jobHandle) != IntPtr.Zero;

    public void AssignProcess(Process process)
    {
        ArgumentNullException.ThrowIfNull(process);
        AssignProcessHandle(process.Handle);
    }

    public void AssignProcessHandle(IntPtr processHandle)
    {
        var handle = Volatile.Read(ref _jobHandle);
        if (handle == IntPtr.Zero)
        {
            throw new ObjectDisposedException(nameof(ChildProcessJobObject));
        }

        if (!AssignProcessToJobObject(handle, processHandle))
        {
            throw new Win32Exception(Marshal.GetLastWin32Error(), "AssignProcessToJobObject failed");
        }
    }

    // The primary thread cannot run user code until job ownership is established.
    internal static Process StartProcess(string application, IReadOnlyList<string> arguments,
        ChildProcessJobObject job, out StreamWriter input, out StreamReader output,
        out StreamReader error, out int processId)
    {
        input = null!;
        output = null!;
        error = null!;
        processId = 0;
        var pipes = new List<SafeFileHandle>();
        var pi = new PROCESS_INFORMATION();
        Process? process = null;
        try
        {
            var childInput = CreateStdioPipe(pipes, out var parentInput, parentReads: false);
            var childOutput = CreateStdioPipe(pipes, out var parentOutput, parentReads: true);
            var childError = CreateStdioPipe(pipes, out var parentError, parentReads: true);
            var startup = new STARTUPINFO
            {
                Size = Marshal.SizeOf<STARTUPINFO>(),
                Flags = 0x00000100, // STARTF_USESTDHANDLES
                Input = childInput.DangerousGetHandle(),
                Output = childOutput.DangerousGetHandle(),
                Error = childError.DangerousGetHandle()
            };
            var commandLine = new StringBuilder(QuoteArgument(application));
            foreach (var argument in arguments)
            {
                commandLine.Append(' ').Append(QuoteArgument(argument));
            }
            if (!CreateProcessW(application, commandLine, IntPtr.Zero, IntPtr.Zero, true,
                0x00000004 | 0x08000000, IntPtr.Zero, null, ref startup, out pi))
            {
                throw new Win32Exception(Marshal.GetLastWin32Error(), "CreateProcessW(CREATE_SUSPENDED) failed");
            }
            childInput.Dispose();
            childOutput.Dispose();
            childError.Dispose();
            processId = pi.ProcessId;
            job.AssignProcessHandle(pi.Process);
            process = Process.GetProcessById(processId);
            // Open the managed process handle while the native handle still protects its identity.
            _ = process.Handle;
            input = new StreamWriter(new FileStream(parentInput, FileAccess.Write, bufferSize: 1), new UTF8Encoding(false));
            output = new StreamReader(new FileStream(parentOutput, FileAccess.Read), Encoding.UTF8);
            error = new StreamReader(new FileStream(parentError, FileAccess.Read), Encoding.UTF8);
            if (ResumeThread(pi.Thread) != 1)
            {
                throw new Win32Exception(Marshal.GetLastWin32Error(), "ResumeThread failed");
            }
            pipes.Clear(); // The three streams now own the parent handles.
            return process;
        }
        catch
        {
            if (pi.Process != IntPtr.Zero)
            {
                if (!TerminateProcess(pi.Process, 1))
                {
                    // Closing the job is the second kernel-enforced termination path.
                    job.Dispose();
                }
                WaitForSingleObject(pi.Process, 800);
            }
            job.Dispose();
            input?.Dispose();
            output?.Dispose();
            error?.Dispose();
            process?.Dispose();
            throw;
        }
        finally
        {
            foreach (var pipe in pipes)
            {
                pipe.Dispose();
            }
            if (pi.Thread != IntPtr.Zero) CloseHandle(pi.Thread);
            if (pi.Process != IntPtr.Zero) CloseHandle(pi.Process);
        }
    }

    private static SafeFileHandle CreateStdioPipe(List<SafeFileHandle> pipes,
        out SafeFileHandle parent, bool parentReads)
    {
        var attributes = new SECURITY_ATTRIBUTES
        {
            Length = Marshal.SizeOf<SECURITY_ATTRIBUTES>(),
            InheritHandle = 1
        };
        if (!CreatePipe(out var read, out var write, ref attributes, 0))
        {
            throw new Win32Exception(Marshal.GetLastWin32Error(), "CreatePipe failed");
        }
        pipes.Add(read);
        pipes.Add(write);
        parent = parentReads ? read : write;
        if (!SetHandleInformation(parent, 1, 0))
        {
            throw new Win32Exception(Marshal.GetLastWin32Error(), "SetHandleInformation failed");
        }
        return parentReads ? write : read;
    }

    private static string QuoteArgument(string value)
    {
        var quoted = new StringBuilder("\"");
        var backslashes = 0;
        foreach (var c in value)
        {
            if (c == '\\')
            {
                backslashes++;
                continue;
            }
            quoted.Append('\\', c == '"' ? backslashes * 2 + 1 : backslashes).Append(c);
            backslashes = 0;
        }
        return quoted.Append('\\', backslashes * 2).Append('"').ToString();
    }

    public static void VerifySelfTest()
    {
        var expectedSize = IntPtr.Size == 8 ? 144 : 112;
        var actualSize = Marshal.SizeOf<JOBOBJECT_EXTENDED_LIMIT_INFORMATION>();
        if (actualSize != expectedSize)
        {
            throw new InvalidOperationException(
                $"JOBOBJECT_EXTENDED_LIMIT_INFORMATION size mismatch: expected {expectedSize}, got {actualSize}");
        }

        using var job = new ChildProcessJobObject();
        if (!job.IsActive)
        {
            throw new InvalidOperationException("ChildProcessJobObject failed to initialize active kernel handle");
        }
        var command = Path.Combine(Environment.SystemDirectory, "ping.exe");
        using var process = StartProcess(command, ["-n", "60", "127.0.0.1"],
            job, out var input, out var output, out var error, out _);
        using (input)
        using (output)
        using (error)
        {
            if (process.WaitForExit(150)) throw new InvalidOperationException("Suspended child did not resume");
            job.Dispose();
            if (!process.WaitForExit(800)) throw new InvalidOperationException("Job close did not kill child");
        }

        // A zero active-process quota forces real AssignProcessToJobObject rejection.
        using var rejectedJob = new ChildProcessJobObject(rejectProcesses: true);
        var rejectedPid = 0;
        try
        {
            using var unexpected = StartProcess(command, ["-n", "60", "127.0.0.1"], rejectedJob,
                out _, out _, out _, out rejectedPid);
            throw new InvalidOperationException("Zero-quota job assignment was accepted");
        }
        catch (Win32Exception)
        {
            if (rejectedPid == 0) throw new InvalidOperationException("Rejection did not exercise suspended creation");
            try
            {
                using var rejected = Process.GetProcessById(rejectedPid);
                if (!rejected.HasExited) throw new InvalidOperationException("Rejected child survived attachment failure");
            }
            catch (ArgumentException)
            {
                // The terminated process has already been removed from the process table.
            }
        }
        EngineStdioBridge.VerifyShutdownSelfTest();
    }

    public void Dispose()
    {
        var handle = Interlocked.Exchange(ref _jobHandle, IntPtr.Zero);
        if (handle != IntPtr.Zero)
        {
            CloseHandle(handle);
        }
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct JOBOBJECT_BASIC_LIMIT_INFORMATION
    {
        public long PerProcessUserTimeLimit;
        public long PerJobUserTimeLimit;
        public uint LimitFlags;
        public UIntPtr MinimumWorkingSetSize;
        public UIntPtr MaximumWorkingSetSize;
        public uint ActiveProcessLimit;
        public UIntPtr Affinity;
        public uint PriorityClass;
        public uint SchedulingClass;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct IO_COUNTERS
    {
        public ulong ReadOperationCount;
        public ulong WriteOperationCount;
        public ulong OtherOperationCount;
        public ulong ReadTransferCount;
        public ulong WriteTransferCount;
        public ulong OtherTransferCount;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct JOBOBJECT_EXTENDED_LIMIT_INFORMATION
    {
        public JOBOBJECT_BASIC_LIMIT_INFORMATION BasicLimitInformation;
        public IO_COUNTERS IoInfo;
        public UIntPtr ProcessMemoryLimit;
        public UIntPtr JobMemoryLimit;
        public UIntPtr PeakProcessMemoryUsed;
        public UIntPtr PeakJobMemoryUsed;
    }

    [DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    private static extern IntPtr CreateJobObjectW(IntPtr lpJobAttributes, string? lpName);

    [StructLayout(LayoutKind.Sequential)]
    private struct SECURITY_ATTRIBUTES
    {
        public int Length;
        public IntPtr SecurityDescriptor;
        public int InheritHandle;
    }

    [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
    private struct STARTUPINFO
    {
        public int Size;
        public string? Reserved;
        public string? Desktop;
        public string? Title;
        public int X, Y, XSize, YSize, XCountChars, YCountChars, FillAttribute, Flags;
        public short ShowWindow, ReservedSize;
        public IntPtr ReservedPointer, Input, Output, Error;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct PROCESS_INFORMATION
    {
        public IntPtr Process, Thread;
        public int ProcessId, ThreadId;
    }

    [DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool CreateProcessW(string application, StringBuilder commandLine,
        IntPtr processAttributes, IntPtr threadAttributes, [MarshalAs(UnmanagedType.Bool)] bool inheritHandles,
        uint flags, IntPtr environment, string? directory, ref STARTUPINFO startup, out PROCESS_INFORMATION process);

    [DllImport("kernel32.dll", SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool CreatePipe(out SafeFileHandle read, out SafeFileHandle write,
        ref SECURITY_ATTRIBUTES attributes, uint size);

    [DllImport("kernel32.dll", SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool SetHandleInformation(SafeFileHandle handle, uint mask, uint flags);

    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern uint ResumeThread(IntPtr thread);

    [DllImport("kernel32.dll", SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool TerminateProcess(IntPtr process, uint exitCode);

    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern uint WaitForSingleObject(IntPtr handle, uint milliseconds);

    [DllImport("kernel32.dll", SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool SetInformationJobObject(
        IntPtr hJob,
        int jobObjectInfoClass,
        IntPtr lpJobObjectInfo,
        uint cbJobObjectInfoLength);

    [DllImport("kernel32.dll", SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool AssignProcessToJobObject(IntPtr hJob, IntPtr hProcess);

    [DllImport("kernel32.dll", SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool CloseHandle(IntPtr hObject);
}
