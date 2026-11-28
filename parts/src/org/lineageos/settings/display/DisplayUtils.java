/*
 * Copyright (C) 2022 The CipherOS Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.lineageos.settings.display;

import android.content.Context;
import android.content.SharedPreferences;
import android.provider.Settings;
import android.util.Log;

import androidx.preference.PreferenceManager;

import org.lineageos.settings.utils.FileUtils;

public final class DisplayUtils {
    private static final String TAG = "DisplayUtils";
    private static final String DISPLAY_PATH =
            "/sys/devices/platform/soc/soc:qcom,dsi-display-primary/";
    private static final String DC_DIMMING = DISPLAY_PATH + "msm_fb_ea_enable";
    private static final String HBM = DISPLAY_PATH + "hbm";
    static final String DC_DIMMING_KEY = "dc_dimming_enable";
    static final String HBM_KEY = "hbm_mode";
    private static final String PREVIOUS_BRIGHTNESS = "hbm_previous_brightness";
    private static final int MAX_BRIGHTNESS = 255;

    private DisplayUtils() {}

    public static boolean isSupported(boolean hbm) {
        String path = hbm ? HBM : DC_DIMMING;
        return FileUtils.isFileReadable(path) && FileUtils.isFileWritable(path);
    }

    public static boolean isEnabled(boolean hbm) {
        String value = FileUtils.readOneLine(hbm ? HBM : DC_DIMMING);
        return value != null && "1".equals(value.trim());
    }

    public static boolean setEnabled(Context context, boolean hbm, boolean enabled) {
        String path = hbm ? HBM : DC_DIMMING;
        if (!isSupported(hbm) || !FileUtils.writeLine(path, enabled ? "1" : "0")) {
            return false;
        }

        SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(context);
        if (hbm && !updateBrightness(context, prefs, enabled)) {
            if (enabled) {
                FileUtils.writeLine(HBM, "0");
            }
            return false;
        }

        prefs.edit().putBoolean(hbm ? HBM_KEY : DC_DIMMING_KEY, enabled).apply();
        return true;
    }

    private static boolean updateBrightness(Context context, SharedPreferences prefs,
            boolean enabled) {
        if (enabled) {
            boolean hasBackup = prefs.contains(PREVIOUS_BRIGHTNESS);
            int previousBrightness = Settings.System.getInt(context.getContentResolver(),
                    Settings.System.SCREEN_BRIGHTNESS, MAX_BRIGHTNESS);
            if (Settings.System.putInt(context.getContentResolver(),
                    Settings.System.SCREEN_BRIGHTNESS, MAX_BRIGHTNESS)) {
                if (!hasBackup) {
                    prefs.edit().putInt(PREVIOUS_BRIGHTNESS, previousBrightness).apply();
                }
                return true;
            }
            return false;
        }

        if (prefs.contains(PREVIOUS_BRIGHTNESS)) {
            int previousBrightness = prefs.getInt(PREVIOUS_BRIGHTNESS, MAX_BRIGHTNESS);
            if (!Settings.System.putInt(context.getContentResolver(),
                    Settings.System.SCREEN_BRIGHTNESS, previousBrightness)) {
                prefs.edit().putBoolean(HBM_KEY, false).apply();
                return false;
            }
            prefs.edit().remove(PREVIOUS_BRIGHTNESS).apply();
        }
        return true;
    }

    public static void restore(Context context) {
        SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(context);
        if (prefs.contains(DC_DIMMING_KEY) && isSupported(false)
                && !setEnabled(context, false, prefs.getBoolean(DC_DIMMING_KEY, false))) {
            Log.w(TAG, "Could not restore DC dimming");
        }
        if ((prefs.contains(HBM_KEY) || prefs.contains(PREVIOUS_BRIGHTNESS)) && isSupported(true)
                && !setEnabled(context, true, prefs.getBoolean(HBM_KEY, false))) {
            Log.w(TAG, "Could not restore HBM or previous brightness");
        }
    }
}
