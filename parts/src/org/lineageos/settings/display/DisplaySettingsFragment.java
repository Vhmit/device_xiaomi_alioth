/*
 * Copyright (C) 2018 The LineageOS Project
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

import android.content.Intent;
import android.os.Bundle;
import android.widget.Toast;

import androidx.preference.SwitchPreferenceCompat;

import com.android.settingslib.widget.SettingsBasePreferenceFragment;

import org.lineageos.settings.R;
import org.lineageos.settings.vpp.VppSettingsActivity;

public class DisplaySettingsFragment extends SettingsBasePreferenceFragment {
    @Override
    public void onCreatePreferences(Bundle savedInstanceState, String rootKey) {
        setPreferencesFromResource(R.xml.display_settings, rootKey);
        bindPreference(DisplayUtils.DC_DIMMING_KEY, false);
        bindPreference(DisplayUtils.HBM_KEY, true);
        findPreference("xiaomi_vpp").setIntent(
                new Intent(requireContext(), VppSettingsActivity.class));
    }

    @Override
    public void onResume() {
        super.onResume();
        refreshPreference(findPreference(DisplayUtils.DC_DIMMING_KEY), false);
        refreshPreference(findPreference(DisplayUtils.HBM_KEY), true);
    }

    private void bindPreference(String key, boolean hbm) {
        SwitchPreferenceCompat preference = findPreference(key);
        preference.setOnPreferenceChangeListener((pref, value) -> {
            if (!DisplayUtils.setEnabled(requireContext(), hbm, (Boolean) value)) {
                Toast.makeText(requireContext(), R.string.display_apply_failed,
                        Toast.LENGTH_SHORT).show();
            }
            refreshPreference(preference, hbm);
            return false;
        });
    }

    private void refreshPreference(SwitchPreferenceCompat preference, boolean hbm) {
        boolean supported = DisplayUtils.isSupported(hbm);
        preference.setEnabled(supported);
        preference.setChecked(supported && DisplayUtils.isEnabled(hbm));
        if (hbm) {
            preference.setSummary(supported ? R.string.hbm_mode_summary
                    : R.string.hbm_enable_summary_not_supported);
        } else {
            preference.setSummary(supported ? R.string.dc_dimming_enable_summary
                    : R.string.dc_dimming_enable_summary_not_supported);
        }
    }
}
