param(
    [Parameter(Mandatory=$true)]
    [string]$DeviceIp,
    [int]$Port = 5555,
    [switch]$PushOfflineMaps
)
$ErrorActionPreference = "Stop"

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
& $adb -s $target install -r $apk
& $adb -s $target push $apk /sdcard/KC97CarLauncher.apk
& $adb -s $target shell "pm grant com.kc97.carlauncher android.permission.ACCESS_FINE_LOCATION"
& $adb -s $target shell "pm grant com.kc97.carlauncher android.permission.ACCESS_COARSE_LOCATION"
& $adb -s $target shell "pm grant com.kc97.carlauncher android.permission.READ_EXTERNAL_STORAGE"
& $adb -s $target shell "pm grant com.kc97.carlauncher android.permission.WRITE_EXTERNAL_STORAGE"
& $adb -s $target shell "pm grant com.kc97.carlauncher android.permission.WRITE_SECURE_SETTINGS"
& $adb -s $target shell "su 0 sh -c 'mkdir -p /kuser/app/KC97CarLauncher && cp /sdcard/KC97CarLauncher.apk /kuser/app/KC97CarLauncher/KC97CarLauncher.apk && chown -R root:root /kuser/app/KC97CarLauncher && chmod 0755 /kuser/app/KC97CarLauncher && chmod 0644 /kuser/app/KC97CarLauncher/KC97CarLauncher.apk && rm -f /sdcard/KC97CarLauncher.apk'"
& $adb -s $target shell "su 0 sh -c 'for p in com.kc97.carlauncher ru.yandex.music com.spotify.music; do grep -q \$p /ksys/etc/accwhitelist.conf || echo \$p >> /ksys/etc/accwhitelist.conf; grep -q \$p /ksys/etc/recentlist.conf || echo \$p >> /ksys/etc/recentlist.conf; done'"
& $adb -s $target shell "su 0 sh -c 'echo \"2 0\" > /proc/ppm/policy/userlimit_max_cpu_core 2>/dev/null; echo 2966 > /proc/ppm/policy/thermal_limit 2>/dev/null; echo 0 > /proc/hps/rush_boost_enabled 2>/dev/null; echo 0 > /proc/hps/input_boost_enabled 2>/dev/null; echo 0 > /sys/devices/system/cpu/cpu8/online 2>/dev/null; echo 0 > /sys/devices/system/cpu/cpu9/online 2>/dev/null'"
& $adb -s $target shell "su 0 setprop persist.adb.tcp.port 5555"
& $adb -s $target shell "su 0 sh -c 'settings put system FloatBar 0; pm disable-user --user 0 com.kte.floatbar >/dev/null 2>&1'"
& $adb -s $target shell "su 1000 sh -c 'CLASSPATH=/kuser/app/KC97CarLauncher/KC97CarLauncher.apk app_process /system/bin com.kc97.carlauncher.MainActivity --pin-static-wifi'"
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

& $adb -s $target shell "am start -n com.kc97.carlauncher/.MainActivity"
Write-Host "Installed & launched KC97 Cockpit v3.1 on $target!"
