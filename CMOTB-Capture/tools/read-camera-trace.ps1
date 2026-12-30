param(
    [Parameter(Mandatory)] [string] $Trace,
    [string] $Camera = '169.254.31.179'
)

$tracePath = (Resolve-Path -LiteralPath $Trace -ErrorAction Stop).Path
$events = Get-WinEvent -Path $tracePath -Oldest |
    Where-Object { $_.ProviderName -eq 'Microsoft-Windows-NDIS-PacketCapture' -and $_.Id -eq 1001 }

foreach ($event in $events) {
    $frame = $event.Properties[3].Value
    if ($frame.Length -lt 54 -or $frame[12] -ne 8 -or $frame[13] -ne 0 -or $frame[23] -ne 6) {
        continue
    }
    $source = $frame[26..29] -join '.'
    $destination = $frame[30..33] -join '.'
    if ($source -ne $Camera -and $destination -ne $Camera) { continue }

    $ipHeaderBytes = ($frame[14] -band 15) * 4
    $tcpStart = 14 + $ipHeaderBytes
    if ($ipHeaderBytes -lt 20 -or $frame.Length -lt $tcpStart + 14) { continue }
    $sourcePort = 256 * $frame[$tcpStart] + $frame[$tcpStart + 1]
    $destinationPort = 256 * $frame[$tcpStart + 2] + $frame[$tcpStart + 3]
    $tcpHeaderBytes = ($frame[$tcpStart + 12] -shr 4) * 4
    $ipBytes = 256 * $frame[16] + $frame[17]

    [pscustomobject] @{
        time_utc = $event.TimeCreated.ToUniversalTime().ToString('o')
        direction = if ($source -eq $Camera) { 'camera_to_pc' } else { 'pc_to_camera' }
        camera_port = if ($source -eq $Camera) { $sourcePort } else { $destinationPort }
        client_port = if ($source -eq $Camera) { $destinationPort } else { $sourcePort }
        payload_bytes = [Math]::Max(0, $ipBytes - $ipHeaderBytes - $tcpHeaderBytes)
        tcp_flags = '0x{0:x2}' -f $frame[$tcpStart + 13]
    }
}
