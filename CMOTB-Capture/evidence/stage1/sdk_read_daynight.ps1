# Read the front-end settings with the signed 32-bit EZVIZ Studio SDK.
$ErrorActionPreference = 'Stop'
if ([IntPtr]::Size -ne 4) { throw 'Use 32-bit Windows PowerShell' }
$studioDirectory = Join-Path $PSScriptRoot 'results\sdk\Studio'
$signature = Get-AuthenticodeSignature -LiteralPath (Join-Path $studioDirectory 'HCNetSDK.dll')
if ($signature.Status -ne 'Valid' -or $signature.SignerCertificate.Subject -notmatch '\u6d77\u5eb7|\u8424\u77f3|HIKVISION|EZVIZ') {
    throw 'SDK vendor signature could not be verified'
}
$declarationsPath = Join-Path $PSScriptRoot 'results\sdk\CHCNetSDK.reference.txt'
$source = [Text.Encoding]::GetEncoding(936).GetString([IO.File]::ReadAllBytes($declarationsPath))
$source = [regex]::Replace($source, '(?s)/\*.*?\*/|//[^\r\n]*', '')
$structs = foreach ($name in @('DEVICEINFO_V30','VIDEOEFFECT','GAIN','WHITEBALANCE','EXPOSURE',
    'GAMMACORRECT','WDR','DAYNIGHT','BACKLIGHT','NOISEREMOVE','CMOSMODECFG','CAMERAPARAMCFG')) {
    $result = [regex]::Match($source, ('\bstruct NET_DVR_'+$name+'\s*\{([^{}]+)\}'))
    if (-not $result.Success) { throw "Missing SDK declaration $name" }
    $body = $result.Groups[1].Value.Replace('SERIALNO_LEN','48').Trim()
    $fields = '(?:(?:\[MarshalAsAttribute\(UnmanagedType\.ByValArray,\s*SizeConst\s*=\s*\d+,\s*ArraySubType\s*=\s*UnmanagedType\.I1\)\])?\s*public (?:byte(?:\[\])?|ushort|uint|NET_DVR_[A-Z0-9_]+)\s+\w+\s*;\s*)+'
    if ($body -notmatch ('^'+$fields+'$')) { throw "Unexpected field type in SDK declaration $name" }
    '[StructLayout(LayoutKind.Sequential)] public struct NET_DVR_' + $name + '{' + $body + '}'
}
$bindings = @'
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
'@
Add-Type -TypeDefinition (($bindings, ($structs -join [Environment]::NewLine), '}') -join [Environment]::NewLine)
if (-not [EzvizLocalSdk]::SetDllDirectory($studioDirectory)) { throw 'SDK directory unavailable' }
$cameraUser = [Console]::ReadLine()
$cameraPassword = [Console]::ReadLine()
if (-not $cameraUser -or -not $cameraPassword) { throw 'No credentials provided' }
if (-not [EzvizLocalSdk]::NET_DVR_Init()) { throw 'SDK initialization failed' }
try {
    $null = [EzvizLocalSdk]::NET_DVR_SetConnectTime(3500, 1)
    $info = New-Object 'EzvizLocalSdk+NET_DVR_DEVICEINFO_V30'
    $sdkSession = [EzvizLocalSdk]::NET_DVR_Login_V30('169.254.31.179', 8000, $cameraUser, $cameraPassword, [ref]$info)
    $cameraPassword = $null
    if ($sdkSession -lt 0) {
        [pscustomobject]@{ result='login_failed'; error=[EzvizLocalSdk]::NET_DVR_GetLastError() } | ConvertTo-Json -Compress
        exit 1
    }
    try {
        [uint32]$layoutSize = 0
        [uint32]$received = 0
        [byte]$mode = 255
        $errorCode = [EzvizLocalSdk]::ReadDayNight($sdkSession, [ref]$layoutSize, [ref]$received, [ref]$mode)
        [pscustomobject]@{ result='authenticated'; error=$errorCode; layout_bytes=$layoutSize; received_bytes=$received; day_night_mode=$mode } |
            ConvertTo-Json -Compress
    }
    finally { $null = [EzvizLocalSdk]::NET_DVR_Logout($sdkSession) }
}
finally { $null = [EzvizLocalSdk]::NET_DVR_Cleanup() }
