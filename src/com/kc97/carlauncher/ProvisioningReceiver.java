package com.kc97.carlauncher;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.util.Log;

/**
 * Non-exported provisioning receiver (`android:exported="false"`, `android:permission="android.permission.WRITE_SECURE_SETTINGS"`).
 * Because it is non-exported, Android's ActivityManager strictly rejects broadcasts from ALL installed third-party apps;
 * only `su 0 am broadcast -n com.kc97.carlauncher/.ProvisioningReceiver ...` (root/ADB during install.ps1) can invoke it.
 */
public class ProvisioningReceiver extends BroadcastReceiver {
    private static final String TAG = "KC97_PROV";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (context == null || intent == null) return;
        SharedPreferences prefs = context.getApplicationContext()
                .getSharedPreferences("kc97_cockpit", Context.MODE_PRIVATE);
        SharedPreferences.Editor ed = prefs.edit();
        boolean changed = false;

        if (intent.hasExtra("set_wifi_adb")) {
            boolean enableAdb = intent.getBooleanExtra("set_wifi_adb", false);
            ed.putBoolean(MainActivity.KEY_WIFI_ADB, enableAdb);
            changed = true;
            Log.i(TAG, "Provisioned Wi-Fi ADB=" + enableAdb);
        }
        if (intent.hasExtra("set_home_ssid")) {
            String ssid = intent.getStringExtra("set_home_ssid");
            ssid = ssid != null ? ssid.trim() : "";
            if (ssid.length() <= 64 && !ssid.contains("\n") && !ssid.contains("\r")) {
                ed.putString(MainActivity.KEY_HOME_WIFI_SSID, ssid);
                changed = true;
            }
        }
        if (intent.hasExtra("set_home_ip")) {
            String ip = intent.getStringExtra("set_home_ip");
            ip = ip != null ? ip.trim() : "";
            if (ip.isEmpty() || MainActivity.isValidIpv4(ip)) {
                ed.putString(MainActivity.KEY_HOME_WIFI_IP, ip);
                changed = true;
            } else {
                Log.w(TAG, "Rejected invalid IPv4 in set_home_ip");
            }
        }
        if (intent.hasExtra("set_home_gw")) {
            String gw = intent.getStringExtra("set_home_gw");
            gw = gw != null ? gw.trim() : "";
            if (gw.isEmpty() || MainActivity.isValidIpv4(gw)) {
                ed.putString(MainActivity.KEY_HOME_WIFI_GW, gw);
                changed = true;
            } else {
                Log.w(TAG, "Rejected invalid IPv4 in set_home_gw");
            }
        }
        if (intent.hasExtra("set_obd_mac")) {
            String mac = ObdBridgeManager.sanitizeMac(intent.getStringExtra("set_obd_mac"));
            ed.putString(MainActivity.KEY_OBD_MAC, mac);
            changed = true;
        }
        if (changed) {
            ed.apply();
        }
    }
}
