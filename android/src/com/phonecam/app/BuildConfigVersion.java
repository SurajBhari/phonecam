package com.phonecam.app;

import android.content.Context;

final class BuildConfigVersion {
    private BuildConfigVersion() { }

    static String name(Context c) {
        try {
            return c.getPackageManager().getPackageInfo(c.getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "0";
        }
    }
}
