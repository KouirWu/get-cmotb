// Local-only, non-invasive HCNetSDK initialization probe.
// It never contacts the camera: login target is 127.0.0.1 with a deliberately
// invalid credential pair, to distinguish init/component-path failures from
// network/authentication failures. 32-bit build required.
using System;
using System.Runtime.InteropServices;
using System.Text;

static class SdkProbe
{
    [DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    static extern bool SetDllDirectory(string path);
    [DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    static extern bool SetCurrentDirectory(string path);

    [StructLayout(LayoutKind.Sequential)]
    struct NET_DVR_DEVICEINFO_V30
    {
        [MarshalAs(UnmanagedType.ByValArray, SizeConst = 48)] public byte[] sSerialNumber;
        public byte byAlarmInPortNum, byAlarmOutPortNum, byDiskNum, byDVRType;
        public byte byChanNum, byStartChan, byAudioChanNum, byIPChanNum;
        public byte byZeroChanNum, byMainProto, bySubProto, bySupport, bySupport1, bySupport2;
        public ushort wDevType;
        public byte bySupport3, byMultiStreamProto, byStartDChan, byStartDTalkChan, byHighDChanNum, bySupport4, byLanguageType;
        [MarshalAs(UnmanagedType.ByValArray, SizeConst = 9)] public byte[] byRes2;
    }

    [DllImport("HCNetSDK.dll")] static extern bool NET_DVR_Init();
    [DllImport("HCNetSDK.dll")] static extern bool NET_DVR_Cleanup();
    [DllImport("HCNetSDK.dll")] static extern uint NET_DVR_GetLastError();
    [DllImport("HCNetSDK.dll")] static extern uint NET_DVR_GetSDKVersion();
    [DllImport("HCNetSDK.dll")] static extern bool NET_DVR_SetConnectTime(uint timeout, uint attempts);
    [DllImport("HCNetSDK.dll")] static extern bool NET_DVR_SetSDKInitCfg(int enumType, IntPtr lpInBuff);
    [DllImport("HCNetSDK.dll", CharSet = CharSet.Ansi)]
    static extern bool NET_DVR_SetLogToFile(uint logLevel, string logDir, bool autoDel);
    [DllImport("HCNetSDK.dll", CharSet = CharSet.Ansi)]
    static extern int NET_DVR_Login_V30(string address, int port, string user, string password, ref NET_DVR_DEVICEINFO_V30 info);
    [DllImport("HCNetSDK.dll")] static extern bool NET_DVR_Logout(int session);

    static void Main(string[] args)
    {
        string mode = args.Length > 0 ? args[0] : "none";
        string studio = args.Length > 1 ? args[1] : ".";
        string logDir = args.Length > 2 ? args[2] : ".";
        string savedCwd = Environment.CurrentDirectory;

        if (mode == "cwd_studio" || mode == "cwd_studio_path2")
            Environment.CurrentDirectory = studio;
        else if (mode == "cwd_ascii_copy")
            Environment.CurrentDirectory = args[3];

        SetDllDirectory(studio);
        Console.WriteLine("mode=" + mode);
        Console.WriteLine("cwd=" + Environment.CurrentDirectory);
        Console.WriteLine("initcfg_called=0");
        if (mode == "path_studio" || mode == "cwd_studio_path2")
            Console.WriteLine("initcfg_result=" + SetSdkPath(studio) + " initcfg_err=" + NET_DVR_GetLastError());
        else if (mode == "path_com")
            Console.WriteLine("initcfg_result=" + SetSdkPath(System.IO.Path.Combine(studio, "HCNetSDKCom")) + " initcfg_err=" + NET_DVR_GetLastError());
        else if (mode == "cwd_ascii_copy")
            Console.WriteLine("initcfg_result=" + SetSdkPath(args[3]) + " initcfg_err=" + NET_DVR_GetLastError());

        try { Console.WriteLine("setlog_result=" + NET_DVR_SetLogToFile(3, logDir, false)); } catch (Exception e) { Console.WriteLine("setlog_ex=" + e.Message); }
        bool init = NET_DVR_Init();
        Console.WriteLine("init_result=" + init + " init_err=" + NET_DVR_GetLastError());
        uint ver = NET_DVR_GetSDKVersion();
        Console.WriteLine("sdk_version_raw=" + ver + " hex=0x" + ver.ToString("X8"));
        if (init)
        {
            NET_DVR_SetConnectTime(1000, 1);
            var info = new NET_DVR_DEVICEINFO_V30();
            info.sSerialNumber = new byte[48];
            info.byRes2 = new byte[9];
            int sid = NET_DVR_Login_V30("127.0.0.1", 8000, "invalid-user-probe", "invalid-pass-probe", ref info);
            uint le = NET_DVR_GetLastError();
            Console.WriteLine("login_localhost_result=" + sid + " login_localhost_err=" + le);
            if (sid >= 0) NET_DVR_Logout(sid);
            NET_DVR_Cleanup();
        }
        Environment.CurrentDirectory = savedCwd;
    }

    static bool SetSdkPath(string path)
    {
        byte[] buf = new byte[256];
        byte[] b = Encoding.Default.GetBytes(path);
        Array.Copy(b, 0, buf, 0, Math.Min(b.Length, 255));
        IntPtr p = Marshal.AllocHGlobal(256);
        try { Marshal.Copy(buf, 0, p, 256); return NET_DVR_SetSDKInitCfg(2, p); }
        finally { Marshal.FreeHGlobal(p); }
    }
}
