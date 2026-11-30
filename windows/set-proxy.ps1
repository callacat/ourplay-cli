#Requires -Version 5.1
<#
.SYNOPSIS
  ourplay-cli 一键系统代理（WinINET）：让 Chrome/Edge 这类跟随系统代理的程序
  走本地 SOCKS5 127.0.0.1:1080。

.DESCRIPTION
  只写当前用户注册表（HKCU\...\Internet Settings），不需要管理员；
  开启前备份原代理设置到 %LOCALAPPDATA%\ourplay\system-proxy-backup.json，
  -Off 时按备份还原。

  先双击运行 ourplay-cli-windows-amd64.exe（保持控制台窗口开着），再跑本脚本。

.EXAMPLE
  powershell -ExecutionPolicy Bypass -File set-proxy.ps1
  powershell -ExecutionPolicy Bypass -File set-proxy.ps1 -Off
#>
param(
  [switch]$Off,
  [string]$SocksAddr = '127.0.0.1:1080'
)

$ErrorActionPreference = 'Stop'
$Key = 'HKCU:\Software\Microsoft\Windows\CurrentVersion\Internet Settings'
$StateDir = Join-Path $env:LOCALAPPDATA 'ourplay'
$Backup = Join-Path $StateDir 'system-proxy-backup.json'

if (-not ('OurplayWinInet' -as [type])) {
  Add-Type -TypeDefinition @'
using System;
using System.Runtime.InteropServices;
public static class OurplayWinInet {
  [DllImport("wininet.dll", SetLastError = true)]
  public static extern bool InternetSetOption(IntPtr hInternet, int dwOption, IntPtr lpBuffer, int dwBufferLength);
}
'@
}

function Update-SystemProxy {
  [void][OurplayWinInet]::InternetSetOption([IntPtr]::Zero, 39, [IntPtr]::Zero, 0)
  [void][OurplayWinInet]::InternetSetOption([IntPtr]::Zero, 37, [IntPtr]::Zero, 0)
}

$cur = Get-ItemProperty -Path $Key -ErrorAction SilentlyContinue
$curEnable = if ($null -ne $cur -and $null -ne $cur.ProxyEnable) { [int]$cur.ProxyEnable } else { 0 }
$curServer = if ($null -ne $cur -and $null -ne $cur.ProxyServer) { [string]$cur.ProxyServer } else { '' }

if ($Off) {
  if (Test-Path $Backup) {
    $b = Get-Content $Backup -Raw | ConvertFrom-Json
    Set-ItemProperty -Path $Key -Name ProxyEnable -Value ([int]$b.ProxyEnable) -Type DWord
    if ([string]$b.ProxyServer) {
      Set-ItemProperty -Path $Key -Name ProxyServer -Value ([string]$b.ProxyServer) -Type String
    } else {
      Remove-ItemProperty -Path $Key -Name ProxyServer -ErrorAction SilentlyContinue
    }
    Remove-Item $Backup -Force
    Write-Host "已还原开启前的系统代理（ProxyEnable=$($b.ProxyEnable) ProxyServer='$($b.ProxyServer)'）"
  } else {
    Set-ItemProperty -Path $Key -Name ProxyEnable -Value 0 -Type DWord
    Write-Host '没有找到备份文件，已直接关闭系统代理（ProxyEnable=0）'
  }
  Update-SystemProxy
  exit 0
}

New-Item -ItemType Directory -Force -Path $StateDir | Out-Null
@{ ProxyEnable = $curEnable; ProxyServer = $curServer } |
  ConvertTo-Json | Set-Content -Path $Backup -Encoding UTF8
Write-Host "原设置已备份到 $Backup"

Set-ItemProperty -Path $Key -Name ProxyServer -Value "socks=$SocksAddr" -Type String
Set-ItemProperty -Path $Key -Name ProxyEnable -Value 1 -Type DWord
Update-SystemProxy

Write-Host "系统代理已指向 SOCKS5 $SocksAddr（Chrome/Edge 一般无需重启，未生效就重开浏览器）"
Write-Host '验证：浏览器打开 https://www.cloudflare.com/cdn-cgi/trace ，loc= 为所选地区即成功'
Write-Host '撤销：powershell -ExecutionPolicy Bypass -File set-proxy.ps1 -Off'