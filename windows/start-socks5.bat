@echo off
chcp 65001 >nul
setlocal
cd /d "%~dp0"

rem OurPlay SOCKS5 端口模式（Windows）：对其他应用开放 0.0.0.0:1080。
rem 不修改系统代理、不接管系统流量——只想给游戏/浏览器的应用单独配代理时用这个。
rem 开放监听强制带认证：账号密码可参数传入（start-socks5.bat user pass 或 user:pass），
rem 不带参数时双击运行会提示输入。
set "AUTH=%~1"
if not "%~2"=="" set "AUTH=%~1:%~2"
if "%AUTH%"=="" (
  set /p "AUTH=请输入 SOCKS5 账号密码（user:pass，必填）: "
)
if "%AUTH%"=="" (
  echo 未输入账号密码，已退出（开放监听必须带认证，避免成为开放代理）。
  pause
  exit /b 1
)

echo SOCKS5 监听 0.0.0.0:1080，认证账号：%AUTH%
echo 其他设备/应用连接：socks5h://%AUTH%@^<本机局域网IP^>:1080
echo 关闭本窗口即停止服务（不会修改系统代理）。
ourplay-cli-windows-amd64.exe -listen 0.0.0.0:1080 -auth "%AUTH%" -region hk
pause
