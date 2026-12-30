param([string]$Action = 'inspect', [int]$X = 0, [int]$Y = 0, [string]$Pane = '')
$ErrorActionPreference='Stop'
Add-Type -AssemblyName UIAutomationClient,System.Drawing,System.Windows.Forms
Add-Type @'
using System;
using System.Runtime.InteropServices;
public class StudioUiNative {
 [StructLayout(LayoutKind.Sequential)] public struct Point { public int x; public int y; }
 [DllImport("user32.dll")] public static extern IntPtr WindowFromPoint(Point p);
 [DllImport("user32.dll")] public static extern uint GetWindowThreadProcessId(IntPtr h,out uint pid);
 [DllImport("user32.dll")] public static extern bool SetWindowPos(IntPtr h,IntPtr pos,int x,int y,int cx,int cy,uint flags);
 [DllImport("user32.dll")] public static extern IntPtr GetAncestor(IntPtr h,uint flags);
 [DllImport("user32.dll")] public static extern IntPtr SetThreadDpiAwarenessContext(IntPtr c);
 [DllImport("user32.dll")] public static extern IntPtr SendMessage(IntPtr h,uint msg,IntPtr w,IntPtr l);
 [DllImport("user32.dll")] public static extern bool PostMessage(IntPtr h,uint msg,IntPtr w,IntPtr l);
 [DllImport("user32.dll")] public static extern bool PrintWindow(IntPtr h,IntPtr dc,uint flags);
 [DllImport("user32.dll")] public static extern bool SetForegroundWindow(IntPtr h);
 [DllImport("user32.dll")] public static extern bool ShowWindow(IntPtr h,int n);
 [DllImport("user32.dll")] public static extern bool SetCursorPos(int x,int y);
 [DllImport("user32.dll")] public static extern void mouse_event(uint f,uint x,uint y,uint d,UIntPtr e);
}
'@
[StudioUiNative]::SetThreadDpiAwarenessContext([IntPtr](-4))|Out-Null
$proc=Get-Process EzvizStudio -ErrorAction Stop | Select-Object -First 1
if($Action -eq 'escape') {
 [StudioUiNative]::PostMessage($proc.MainWindowHandle,0x100,[IntPtr]27,[IntPtr]::Zero)|Out-Null
 [StudioUiNative]::PostMessage($proc.MainWindowHandle,0x101,[IntPtr]27,[IntPtr]::Zero)|Out-Null
 Start-Sleep -Milliseconds 300
}
if($Action -eq 'physical') {
 $shell=New-Object -ComObject WScript.Shell
 $null=$shell.AppActivate($proc.Id)
 $window=$proc.MainWindowHandle
 if($Pane) {
  $findPane=New-Object Windows.Automation.PropertyCondition([Windows.Automation.AutomationElement]::NameProperty,$Pane)
  $widget=[Windows.Automation.AutomationElement]::RootElement.FindAll([Windows.Automation.TreeScope]::Descendants,$findPane)|Where-Object {$_.Current.ProcessId -eq $proc.Id -and !$_.Current.IsOffscreen}|Select-Object -First 1
  if(!$widget){throw 'Studio pane is not visible'}
  $window=[StudioUiNative]::GetAncestor([IntPtr]$widget.Current.NativeWindowHandle,2)
 }
 [StudioUiNative]::SetWindowPos($window,[IntPtr](-1),0,0,0,0,3)|Out-Null
 try {
 $point=New-Object StudioUiNative+Point
 $point.x=$X
 $point.y=$Y
 $hit=[StudioUiNative]::WindowFromPoint($point)
 [uint32]$owner=0
 [StudioUiNative]::GetWindowThreadProcessId($hit,[ref]$owner)|Out-Null
 if($owner -ne $proc.Id){throw 'Covered Studio control; click cancelled'}
 $clicked=[Windows.Automation.AutomationElement]::FromHandle($hit).Current
 'Hit {0} | {1} | {2}' -f $clicked.Name,$clicked.ClassName,$clicked.BoundingRectangle
 [StudioUiNative]::SetCursorPos($X,$Y)|Out-Null
 [StudioUiNative]::mouse_event(2,0,0,0,[UIntPtr]::Zero)
 [StudioUiNative]::mouse_event(4,0,0,0,[UIntPtr]::Zero)
 Start-Sleep -Milliseconds 550
 } finally {
  [StudioUiNative]::SetWindowPos($window,[IntPtr](-2),0,0,0,0,3)|Out-Null
 }
}
if($Action -eq 'raise') {
 $key=New-Object Windows.Automation.PropertyCondition([Windows.Automation.AutomationElement]::NameProperty,$Pane)
 $target=[Windows.Automation.AutomationElement]::RootElement.FindAll([Windows.Automation.TreeScope]::Descendants,$key) | Where-Object {$_.Current.ProcessId -eq $proc.Id -and !$_.Current.IsOffscreen} | Select-Object -First 1
 if(!$target){throw 'Studio pane is not visible'}
 [StudioUiNative]::SetWindowPos([IntPtr]$target.Current.NativeWindowHandle,[IntPtr](-1),0,0,0,0,3)|Out-Null
 [StudioUiNative]::SetForegroundWindow([IntPtr]$target.Current.NativeWindowHandle)|Out-Null
}
if($Action -eq 'click' -or $Action -eq 'right') {
 $windows=[Windows.Automation.AutomationElement]::RootElement.FindAll([Windows.Automation.TreeScope]::Children,[Windows.Automation.Condition]::TrueCondition)
 $matches=foreach($win in $windows) {
  if($win.Current.ProcessId -ne $proc.Id){continue}
  $items=@($win)+@($win.FindAll([Windows.Automation.TreeScope]::Descendants,[Windows.Automation.Condition]::TrueCondition))
  $items|Where-Object { !$_.Current.IsOffscreen -and $_.Current.NativeWindowHandle -ne 0 -and $_.Current.BoundingRectangle.Contains($X,$Y) }
 }
 $target=$matches|Sort-Object {$_.Current.BoundingRectangle.Width*$_.Current.BoundingRectangle.Height}|Select-Object -First 1
 if(!$target){throw 'No target application control at coordinates'}
 $r=$target.Current.BoundingRectangle
 $position=([int]($Y-$r.Y) -shl 16) -bor [int]($X-$r.X)
 Write-Output ('Target: ' + $target.Current.Name)
 $down=0x201; $up=0x202; $button=1
 if($Action -eq 'right'){$down=0x204;$up=0x205;$button=2}
 [StudioUiNative]::PostMessage([IntPtr]$target.Current.NativeWindowHandle,$down,[IntPtr]$button,[IntPtr]$position)|Out-Null
 [StudioUiNative]::PostMessage([IntPtr]$target.Current.NativeWindowHandle,$up,[IntPtr]::Zero,[IntPtr]$position)|Out-Null
 Start-Sleep -Milliseconds 400
}
if($Action -eq 'show') {
 [StudioUiNative]::ShowWindow($proc.MainWindowHandle,9)|Out-Null
 [StudioUiNative]::SetForegroundWindow($proc.MainWindowHandle)|Out-Null
}
$out=Join-Path $PSScriptRoot '../evidence/studio-control'
New-Item -ItemType Directory -Force $out|Out-Null
$root=[Windows.Automation.AutomationElement]::FromHandle($proc.MainWindowHandle)
if($Pane) {
 $root=[Windows.Automation.AutomationElement]::RootElement.FindAll([Windows.Automation.TreeScope]::Descendants,(New-Object Windows.Automation.PropertyCondition([Windows.Automation.AutomationElement]::NameProperty,$Pane))) | Where-Object {$_.Current.ProcessId -eq $proc.Id -and !$_.Current.IsOffscreen} | Select-Object -First 1
 if(!$root){throw 'Requested Studio pane not visible'}
}
$rect=$root.Current.BoundingRectangle
$area=New-Object Drawing.Rectangle([int]$rect.X,[int]$rect.Y,[int]$rect.Width,[int]$rect.Height)
$bitmap=New-Object Drawing.Bitmap($area.Width,$area.Height)
$graphics=[Drawing.Graphics]::FromImage($bitmap)
$dc=$graphics.GetHdc()
try { [StudioUiNative]::PrintWindow([IntPtr]$root.Current.NativeWindowHandle,$dc,2)|Out-Null }
finally { $graphics.ReleaseHdc($dc) }
$bitmap.Save((Join-Path $out 'current.png'))
$graphics.Dispose()
$bitmap.Dispose()
$windows=[Windows.Automation.AutomationElement]::RootElement.FindAll([Windows.Automation.TreeScope]::Children,[Windows.Automation.Condition]::TrueCondition)
foreach($win in $windows) {
 if($win.Current.ProcessId -ne $proc.Id) {continue}
 $nodes=$win.FindAll([Windows.Automation.TreeScope]::Descendants,[Windows.Automation.Condition]::TrueCondition)
 foreach($node in $nodes) {
  $c=$node.Current
  if($c.IsPassword -or $c.IsOffscreen){continue}
  if($c.Name -or $c.ControlType.ProgrammaticName -match 'Button|Combo|Edit|Tree') {
   $r=$c.BoundingRectangle
   '{0} | {1} | {2} | {3}' -f $c.ControlType.ProgrammaticName,$c.Name,$c.AutomationId,$r
  }
 }
}
