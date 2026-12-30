using System;
using System.Runtime.InteropServices;
public static class EzvizLocalSdk {
    [DllImport("kernel32.dll", CharSet=CharSet.Unicode)]
    public static extern bool SetDllDirectory(string path);
    [DllImport("HCNetSDK.dll")]
    public static extern bool NET_DVR_Init();
    [DllImport("HCNetSDK.dll")]
    public static extern bool NET_DVR_Cleanup();
    [DllImport("HCNetSDK.dll")]
    public static extern bool NET_DVR_SetConnectTime(uint timeout, uint attempts);
    [DllImport("HCNetSDK.dll")]
    public static extern uint NET_DVR_GetLastError();
    [DllImport("HCNetSDK.dll", CharSet=CharSet.Ansi)]
    public static extern int NET_DVR_Login_V30(string address, ushort port, string user, string password, out NET_DVR_DEVICEINFO_V30 info);
    [DllImport("HCNetSDK.dll")]
    public static extern bool NET_DVR_Logout(int session);
    [DllImport("HCNetSDK.dll")]
    public static extern bool NET_DVR_GetDVRConfig(int session, uint command, int channel, ref NET_DVR_CAMERAPARAMCFG cfg, uint capacity, out uint received);
    public static uint ReadDayNight(int session, out uint size, out uint received, out byte mode) {
        var cfg = new NET_DVR_CAMERAPARAMCFG();
        size = (uint)Marshal.SizeOf(typeof(NET_DVR_CAMERAPARAMCFG));
        cfg.dwSize = size;
        mode = 255;
        if (!NET_DVR_GetDVRConfig(session, 1067, -1, ref cfg, size, out received)) return NET_DVR_GetLastError();
        if (cfg.dwSize == size && received == size) mode = cfg.struDayNight.byDayNightFilterType;
        return 0;
    }
    [DllImport("HCNetSDK.dll")]
    public static extern bool NET_DVR_SetSDKInitCfg(int type, IntPtr config);

    public static bool PrepareSdk() {
        // NET_DVR_LOCAL_SDK_PATH: 256 char path and 128 reserved bytes.
        var path = new byte[384];
        var relative = System.Text.Encoding.ASCII.GetBytes(".\\");
        Array.Copy(relative, path, relative.Length);
        var pinned = GCHandle.Alloc(path, GCHandleType.Pinned);
        try {
            bool ready = NET_DVR_SetSDKInitCfg(2, pinned.AddrOfPinnedObject());
            Console.WriteLine("component_path="+ready+" code="+NET_DVR_GetLastError());
            return ready;
        }
        finally { pinned.Free(); }
    }
    public static int Main() {
        Console.WriteLine("SDK ready for local credentials");
        string user = Console.ReadLine();
        var secret = new System.Text.StringBuilder();
        for (ConsoleKeyInfo key = Console.ReadKey(true); key.Key != ConsoleKey.Enter; key = Console.ReadKey(true)) {
            if (!Char.IsControl(key.KeyChar)) secret.Append(key.KeyChar);
        }
        string password = secret.ToString();
        secret.Clear();
        if (String.IsNullOrEmpty(user) || String.IsNullOrEmpty(password)) return 4;
        PrepareSdk();
        if (!NET_DVR_Init()) {
            Console.WriteLine("init_error="+NET_DVR_GetLastError());
            return 5;
        }
        try {
            NET_DVR_SetConnectTime(4000, 1);
            NET_DVR_DEVICEINFO_V30 info;
            int session = NET_DVR_Login_V30("169.254.31.179", 8000, user, password, out info);
            password = null;
            if (session < 0) {
                Console.WriteLine("login_error="+NET_DVR_GetLastError());
                return 6;
            }
            try {
                uint size, received;
                byte mode;
                uint error = ReadDayNight(session, out size, out received, out mode);
                Console.WriteLine("authenticated=1 read_error="+error+" layout="+size+" received="+received+" mode="+mode);
                return error==0 && mode<6 ? 0 : 7;
            }
            finally { NET_DVR_Logout(session); }
        }
        finally { NET_DVR_Cleanup(); }
    }
[StructLayout(LayoutKind.Sequential)] public struct NET_DVR_DEVICEINFO_V30{[MarshalAsAttribute(UnmanagedType.ByValArray, SizeConst = 48, ArraySubType = UnmanagedType.I1)]
            public byte[] sSerialNumber;  
            public byte byAlarmInPortNum;		        
            public byte byAlarmOutPortNum;		        
            public byte byDiskNum;				    
            public byte byDVRType;				    
            public byte byChanNum;				    
            public byte byStartChan;			        
            public byte byAudioChanNum;                
            public byte byIPChanNum;					
            public byte byZeroChanNum;			
            public byte byMainProto;			
            public byte bySubProto;				
            public byte bySupport;        
            
            
            
            
            
            
            
	        
            public byte bySupport1;        
	        
	        
	        
	        
	        
	        
	        
            public byte bySupport2; 
            public ushort wDevType;              
            public byte bySupport3; 
							
							
                            
							
							
							

            public byte byMultiStreamProto;
            public byte byStartDChan;		
            public byte byStartDTalkChan;	
            public byte byHighDChanNum;		
            public byte bySupport4;
            public byte byLanguageType;
						
						
						
            [MarshalAsAttribute(UnmanagedType.ByValArray, SizeConst = 9, ArraySubType = UnmanagedType.I1)]
            public byte[] byRes2;}
[StructLayout(LayoutKind.Sequential)] public struct NET_DVR_VIDEOEFFECT{public byte byBrightnessLevel; 
            public byte byContrastLevel; 
            public byte bySharpnessLevel; 
            public byte bySaturationLevel; 
            public byte byHueLevel; 
            public byte byEnableFunc; 
            public byte byLightInhibitLevel; 
            public byte byGrayLevel;}
[StructLayout(LayoutKind.Sequential)] public struct NET_DVR_GAIN{public byte byGainLevel; 
            public byte byGainUserSet; 
            [MarshalAsAttribute(UnmanagedType.ByValArray, SizeConst = 2, ArraySubType = UnmanagedType.I1)]
            public byte[] byRes;
            public uint dwMaxGainValue;}
[StructLayout(LayoutKind.Sequential)] public struct NET_DVR_WHITEBALANCE{public byte byWhiteBalanceMode; 
            public byte byWhiteBalanceModeRGain; 
            public byte byWhiteBalanceModeBGain; 
            [MarshalAsAttribute(UnmanagedType.ByValArray, SizeConst = 5, ArraySubType = UnmanagedType.I1)]
            public byte[] byRes;}
[StructLayout(LayoutKind.Sequential)] public struct NET_DVR_EXPOSURE{public byte byExposureMode; 
            public byte byAutoApertureLevel;  
            [MarshalAsAttribute(UnmanagedType.ByValArray, SizeConst = 2, ArraySubType = UnmanagedType.I1)]
            public byte[] byRes;
            public uint dwVideoExposureSet;         
            public uint dwExposureUserSet;    
            public uint dwRes;}
[StructLayout(LayoutKind.Sequential)] public struct NET_DVR_GAMMACORRECT{public byte byGammaCorrectionEnabled; 
            public byte byGammaCorrectionLevel; 
            [MarshalAsAttribute(UnmanagedType.ByValArray, SizeConst = 6, ArraySubType = UnmanagedType.I1)]
            public byte[] byRes;}
[StructLayout(LayoutKind.Sequential)] public struct NET_DVR_WDR{public byte byWDREnabled; 
            public byte byWDRLevel1; 
            public byte byWDRLevel2; 
            public byte byWDRContrastLevel; 
            [MarshalAsAttribute(UnmanagedType.ByValArray, SizeConst = 16, ArraySubType = UnmanagedType.I1)]
            public byte[] byRes;}
[StructLayout(LayoutKind.Sequential)] public struct NET_DVR_DAYNIGHT{public byte byDayNightFilterType; 
            public byte bySwitchScheduleEnabled; 
            
            public byte byBeginTime; 
            public byte byEndTime; 
            
            public byte byDayToNightFilterLevel; 
            public byte byNightToDayFilterLevel; 
            public byte byDayNightFilterTime;
            
            public byte byBeginTimeMin; 
            public byte byBeginTimeSec; 
            public byte byEndTimeMin; 
            public byte byEndTimeSec; 
	        
            public byte byAlarmTrigState;}
[StructLayout(LayoutKind.Sequential)] public struct NET_DVR_BACKLIGHT{public byte byBacklightMode; 
            public byte byBacklightLevel; 
            [MarshalAsAttribute(UnmanagedType.ByValArray, SizeConst = 2, ArraySubType = UnmanagedType.I1)]
            public byte[] byRes1;
            public uint dwPositionX1; 
            public uint dwPositionY1; 
            public uint dwPositionX2; 
            public uint dwPositionY2; 
            [MarshalAsAttribute(UnmanagedType.ByValArray, SizeConst = 4, ArraySubType = UnmanagedType.I1)]
            public byte[] byRes2;}
[StructLayout(LayoutKind.Sequential)] public struct NET_DVR_NOISEREMOVE{public byte byDigitalNoiseRemoveEnable; 
            public byte byDigitalNoiseRemoveLevel; 
            public byte bySpectralLevel;       
            public byte byTemporalLevel;   
            public byte byDigitalNoiseRemove2DEnable;         	
            public byte byDigitalNoiseRemove2DLevel;            
            [MarshalAsAttribute(UnmanagedType.ByValArray, SizeConst = 2, ArraySubType = UnmanagedType.I1)]
            public byte[] byRes;}
[StructLayout(LayoutKind.Sequential)] public struct NET_DVR_CMOSMODECFG{public byte byCaptureMod;   
            public byte byBrightnessGate;
            public byte byCaptureGain1;   
            public byte byCaptureGain2;   
            public uint dwCaptureShutterSpeed1;
            public uint dwCaptureShutterSpeed2;
            [MarshalAsAttribute(UnmanagedType.ByValArray, SizeConst = 4, ArraySubType = UnmanagedType.I1)]
            public byte[] byRes;}
[StructLayout(LayoutKind.Sequential)] public struct NET_DVR_CAMERAPARAMCFG{public uint dwSize;
            public NET_DVR_VIDEOEFFECT struVideoEffect;    
            public NET_DVR_GAIN struGain;
            public NET_DVR_WHITEBALANCE struWhiteBalance;
            public NET_DVR_EXPOSURE struExposure; 
            public NET_DVR_GAMMACORRECT struGammaCorrect;
            public NET_DVR_WDR struWdr;
            public NET_DVR_DAYNIGHT struDayNight;
            public NET_DVR_BACKLIGHT struBackLight;
            public NET_DVR_NOISEREMOVE struNoiseRemove;
            public byte byPowerLineFrequencyMode; 
            public byte byIrisMode;     
            public byte byMirror ;  
            public byte byDigitalZoom;  
            public byte byDeadPixelDetect;   
            public byte byBlackPwl; 
            public byte byEptzGate;
            public byte byLocalOutputGate;
				     
					 
					 
					 
					 
					 
					 
					 
			         
					 
					 
					 
					 
					 
					 
					 
					 
					 
            public byte byCoderOutputMode;
            public byte byLineCoding; 
            public byte byDimmerMode; 
            public byte byPaletteMode; 
            public byte byEnhancedMode; 
            public byte byDynamicContrastEN;    
            public byte byDynamicContrast;    
            public byte byJPEGQuality;    
            public NET_DVR_CMOSMODECFG struCmosModeCfg;
            public byte byFilterSwitch; 
            public byte byFocusSpeed; 
            public byte byAutoCompensationInterval; 
            public byte bySceneMode;}
}