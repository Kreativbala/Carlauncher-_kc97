param(
    [Parameter(Mandatory=$false)]
    [string]$DeviceIp = "",
    [int]$Port = 5555,
    [switch]$PushOfflineMaps,
    [switch]$EnableWifiAdb,
    [switch]$DisableWifiAdb,
    [string]$HomeWifiSsid = "",
    [string]$HomeWifiIp = "",
    [string]$HomeWifiGateway = "",
    [string]$ObdMac = ""
)
$ErrorActionPreference = "Stop"

# Optional gitignored local environment overrides (keeps personal IP / Wi-Fi SSID / OBD MAC out of public Git)
$localEnv = Join-Path $PSScriptRoot "local.env.ps1"
if (Test-Path $localEnv) {
    . $localEnv
}
if ([string]::IsNullOrWhiteSpace($DeviceIp)) {
    throw "DeviceIp is required! Pass -DeviceIp <HEAD_UNIT_IP> or set `$DeviceIp in local.env.ps1."
}
$wantWifiAdb = ($EnableWifiAdb.IsPresent -and -not $DisableWifiAdb.IsPresent)

# Locate adb from PATH or Android SDK
$adbCmd = Get-Command adb.exe -ErrorAction SilentlyContinue
$adb = if ($adbCmd) {
    $adbCmd.Source
} elseif ($env:ANDROID_HOME -and (Test-Path "$env:ANDROID_HOME\platform-tools\adb.exe")) {
    "$env:ANDROID_HOME\platform-tools\adb.exe"
} elseif (Test-Path "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe") {
    "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe"
} else {
    throw "adb.exe not found! Add Android platform-tools to PATH or set ANDROID_HOME."
}

$apk = Join-Path $PSScriptRoot "KC97-Cockpit-Launcher.apk"
if (-not (Test-Path $apk)) { throw "APK not found at $apk. Run .\build.ps1 first." }
$target = "${DeviceIp}:${Port}"

& $adb connect $target
& $adb -s $target push $apk /sdcard/KC97CarLauncher.apk
& $adb -s $target shell "su 0 pm install -r /sdcard/KC97CarLauncher.apk"
& $adb -s $target shell "pm grant com.kc97.carlauncher android.permission.ACCESS_FINE_LOCATION"
& $adb -s $target shell "pm grant com.kc97.carlauncher android.permission.ACCESS_COARSE_LOCATION"
& $adb -s $target shell "pm grant com.kc97.carlauncher android.permission.READ_EXTERNAL_STORAGE"
& $adb -s $target shell "pm grant com.kc97.carlauncher android.permission.WRITE_EXTERNAL_STORAGE"
& $adb -s $target shell "pm grant com.kc97.carlauncher android.permission.WRITE_SECURE_SETTINGS"
& $adb -s $target shell "su 0 sh -c 'mkdir -p /kuser/app/KC97CarLauncher && cp /sdcard/KC97CarLauncher.apk /kuser/app/KC97CarLauncher/KC97CarLauncher.apk && chown -R root:root /kuser/app/KC97CarLauncher && chmod 0755 /kuser/app/KC97CarLauncher && chmod 0644 /kuser/app/KC97CarLauncher/KC97CarLauncher.apk && rm -f /sdcard/KC97CarLauncher.apk'"
# Clean any legacy blank lines and register exact package names without nested $p shell expansion
& $adb -s $target shell "su 0 sh -c 'sed -i /^[[:space:]]*$/d /ksys/etc/accwhitelist.conf /ksys/etc/recentlist.conf 2>/dev/null || true'"
foreach ($pkg in @("com.kc97.carlauncher", "ru.yandex.music", "com.spotify.music")) {
    & $adb -s $target shell "su 0 sh -c 'grep -qxF $pkg /ksys/etc/accwhitelist.conf 2>/dev/null || echo $pkg >> /ksys/etc/accwhitelist.conf; grep -qxF $pkg /ksys/etc/recentlist.conf 2>/dev/null || echo $pkg >> /ksys/etc/recentlist.conf'"
}
if ($wantWifiAdb) {
    & $adb -s $target shell "su 0 setprop persist.adb.tcp.port 5555"
} else {
    & $adb -s $target shell "su 0 setprop persist.adb.tcp.port ''"
}
& $adb -s $target shell "su 0 sh -c 'settings put system FloatBar 0; settings put secure anr_show_background 0; pm disable-user --user 0 com.kte.floatbar >/dev/null 2>&1'"
& $adb -s $target shell "su 0 sh -c 'pm disable com.kc97.carlauncher/com.kc97.carlauncher.CarMediaListenerService >/dev/null 2>&1; pm enable com.kc97.carlauncher/com.kc97.carlauncher.CarMediaListenerService >/dev/null 2>&1'"
& $adb -s $target shell "su 0 cmd package compile -m speed-profile -f com.kc97.carlauncher"
& $adb -s $target shell "su 0 cmd package set-home-activity com.kc97.carlauncher/.MainActivity"

if ($PushOfflineMaps) {
    $tar = Join-Path $PSScriptRoot "chuy_issyk_kul_tiles.tar"
    if (Test-Path $tar) {
        Write-Host "Pushing offline map pack..."
        & $adb -s $target push $tar /sdcard/offline_tiles.tar
        & $adb -s $target shell "mkdir -p /sdcard/KC97MapCache && tar -xf /sdcard/offline_tiles.tar -C /sdcard/KC97MapCache && rm -f /sdcard/offline_tiles.tar"
    } else {
        Write-Warning "Offline map archive not found. Run 'python fetch_offline_maps.py' first."
    }
}

# Provision preferences via non-exported ProvisioningReceiver (invocable strictly by root/ADB, blocked for all 3rd-party apps!)
$wifiAdbBool = if ($wantWifiAdb) { "true" } else { "false" }
$provArgs = "--ez set_wifi_adb $wifiAdbBool"
if (-not [string]::IsNullOrWhiteSpace($HomeWifiSsid) -and -not [string]::IsNullOrWhiteSpace($HomeWifiIp)) {
    $safeSsid = $HomeWifiSsid.Replace("'", "")
    $provArgs += " --es set_home_ssid '$safeSsid' --es set_home_ip '$HomeWifiIp'"
    if (-not [string]::IsNullOrWhiteSpace($HomeWifiGateway)) {
        $provArgs += " --es set_home_gw '$HomeWifiGateway'"
    }
}
if (-not [string]::IsNullOrWhiteSpace($ObdMac)) {
    $provArgs += " --es set_obd_mac '$ObdMac'"
}
& $adb -s $target shell "su 0 am broadcast --include-stopped-packages -n com.kc97.carlauncher/.ProvisioningReceiver $provArgs"
& $adb -s $target shell "am start -n com.kc97.carlauncher/.MainActivity"
Write-Host "Installed & launched KC97 Cockpit v4.2.1 on $target (Wi-Fi ADB=$wifiAdbBool)!"
