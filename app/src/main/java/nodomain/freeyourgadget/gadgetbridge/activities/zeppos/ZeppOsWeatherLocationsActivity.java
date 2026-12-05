/*  Copyright (C) 2026 Gadgetbridge contributors

    This file is part of Gadgetbridge.

    Gadgetbridge is free software: you can redistribute it and/or modify
    it under the terms of the GNU Affero General Public License as published
    by the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.

    Gadgetbridge is distributed in the hope that it will be useful,
    but WITHOUT ANY WARRANTY; without even the implied warranty of
    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
    GNU Affero General Public License for more details.

    You should have received a copy of the GNU Affero General Public License
    along with this program.  If not, see <https://www.gnu.org/licenses/>. */
package nodomain.freeyourgadget.gadgetbridge.activities.zeppos;

import android.content.SharedPreferences;
import android.os.Bundle;
import android.text.InputType;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import nodomain.freeyourgadget.gadgetbridge.GBApplication;
import nodomain.freeyourgadget.gadgetbridge.R;
import nodomain.freeyourgadget.gadgetbridge.activities.AbstractGBActivity;
import nodomain.freeyourgadget.gadgetbridge.impl.GBDevice;
import nodomain.freeyourgadget.gadgetbridge.model.WeatherSpec;
import nodomain.freeyourgadget.gadgetbridge.model.weather.Weather;
import nodomain.freeyourgadget.gadgetbridge.service.devices.huami.zeppos.services.ZeppOsWeatherService;

public class ZeppOsWeatherLocationsActivity extends AbstractGBActivity {
    private GBDevice device;
    private SharedPreferences prefs;
    private ListView listView;
    private TextView currentView;
    private TextView defaultView;
    private final List<Location> locations = new ArrayList<>();

    private final SharedPreferences.OnSharedPreferenceChangeListener prefListener =
            (sharedPreferences, key) -> {
                if (ZeppOsWeatherService.PREF_LOCATIONS.equals(key)
                        || ZeppOsWeatherService.PREF_CURRENT_NAME.equals(key)
                        || ZeppOsWeatherService.PREF_DEFAULT_NAME.equals(key)
                        || ZeppOsWeatherService.PREF_DEFAULT_KEY.equals(key)) {
                    runOnUiThread(this::reload);
                }
            };

    @Override
    protected void onCreate(final Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        device = getIntent().getParcelableExtra(GBDevice.EXTRA_DEVICE);
        if (device == null) {
            finish();
            return;
        }
        prefs = GBApplication.getDeviceSpecificSharedPrefs(device.getAddress());
        setContentView(buildLayout());
        prefs.registerOnSharedPreferenceChangeListener(prefListener);
        reload();
        requestLocations();
    }

    @Override
    protected void onDestroy() {
        if (prefs != null) {
            prefs.unregisterOnSharedPreferenceChangeListener(prefListener);
        }
        super.onDestroy();
    }

    private View buildLayout() {
        final LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        final int padding = (int) (16 * getResources().getDisplayMetrics().density);
        root.setPadding(padding, padding, padding, padding);

        currentView = new TextView(this);
        defaultView = new TextView(this);
        root.addView(currentView);
        root.addView(defaultView);

        listView = new ListView(this);
        listView.setChoiceMode(ListView.CHOICE_MODE_SINGLE);
        root.addView(listView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        root.addView(buttonRow(
                button(R.string.zepp_os_weather_refresh, v -> requestLocations()),
                button(R.string.zepp_os_weather_update, v -> updateWeather())
        ));
        root.addView(buttonRow(
                button(R.string.zepp_os_weather_add, v -> showAddDialog()),
                button(R.string.zepp_os_weather_delete, v -> deleteSelected())
        ));
        root.addView(buttonRow(
                button(R.string.zepp_os_weather_set_current, v -> setSelectedCurrent()),
                button(R.string.zepp_os_weather_set_default, v -> setSelectedDefault())
        ));
        return root;
    }

    private LinearLayout buttonRow(final View... views) {
        final LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        for (final View view : views) {
            row.addView(view, new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        }
        return row;
    }

    private Button button(final int text, final View.OnClickListener listener) {
        final Button button = new Button(this);
        button.setText(text);
        button.setOnClickListener(listener);
        return button;
    }

    private void reload() {
        final Location previous = selectedOrNull();
        currentView.setText(getString(R.string.zepp_os_weather_current,
                prefs.getString(ZeppOsWeatherService.PREF_CURRENT_NAME, "-")));
        defaultView.setText(getString(R.string.zepp_os_weather_default,
                prefs.getString(ZeppOsWeatherService.PREF_DEFAULT_NAME, "-")));

        locations.clear();
        try {
            final JSONArray array = new JSONArray(
                    prefs.getString(ZeppOsWeatherService.PREF_LOCATIONS, "[]"));
            for (int i = 0; i < array.length(); i++) {
                final JSONObject object = array.getJSONObject(i);
                locations.add(new Location(object.optString("key"), object.optString("name")));
            }
        } catch (final Exception ignored) {
        }

        final List<String> labels = new ArrayList<>(locations.size());
        for (final Location location : locations) {
            labels.add(location.name + "\n" + location.key);
        }
        listView.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_list_item_single_choice, labels));

        if (previous != null) {
            for (int i = 0; i < locations.size(); i++) {
                if (locations.get(i).key.equals(previous.key)) {
                    listView.setItemChecked(i, true);
                    break;
                }
            }
        }
    }

    private Location selectedOrNull() {
        final int position = listView == null ? -1 : listView.getCheckedItemPosition();
        if (position < 0 || position >= locations.size()) {
            return null;
        }
        return locations.get(position);
    }

    private Location findLocation(final String key) {
        for (final Location location : locations) {
            if (location.key.equals(key)) {
                return location;
            }
        }
        return null;
    }

    private Location selected() {
        final Location location = selectedOrNull();
        if (location == null) {
            Toast.makeText(this, R.string.zepp_os_weather_select_first, Toast.LENGTH_SHORT).show();
        }
        return location;
    }

    private void requestLocations() {
        final Bundle options = new Bundle();
        options.putBoolean("weather_locations", true);
        GBApplication.deviceService(device).onWeatherLocationAction(options);
    }

    private void updateWeather() {
        final Bundle options = new Bundle();
        options.putBoolean("weather_refresh_all", true);
        GBApplication.deviceService(device).onWeatherLocationAction(options);
        Toast.makeText(this, R.string.zepp_os_weather_update_sent, Toast.LENGTH_SHORT).show();
    }

    private void deleteSelected() {
        final Location location = selected();
        if (location == null) {
            return;
        }
        new AlertDialog.Builder(this)
                .setMessage(getString(R.string.zepp_os_weather_delete_confirm, location.name))
                .setPositiveButton(android.R.string.ok, (dialog, which) -> {
                    final Location current = findLocation(location.key);
                    if (current == null) {
                        Toast.makeText(this, R.string.zepp_os_weather_location_missing, Toast.LENGTH_SHORT).show();
                        return;
                    }
                    final Bundle options = locationOptions(current);
                    options.putBoolean("weather_location_delete", true);
                    GBApplication.deviceService(device).onWeatherLocationAction(options);
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void setSelectedCurrent() {
        final Location location = selected();
        if (location == null) {
            return;
        }
        final Bundle options = locationOptions(location);
        options.putBoolean("weather_location_current", true);
        GBApplication.deviceService(device).onWeatherLocationAction(options);
    }

    private void setSelectedDefault() {
        final Location location = selected();
        if (location == null) {
            return;
        }
        final Bundle options = locationOptions(location);
        options.putBoolean("weather_location_default", true);
        GBApplication.deviceService(device).onWeatherLocationAction(options);
    }

    private Bundle locationOptions(final Location location) {
        final Bundle options = new Bundle();
        options.putString("weather_location_key", location.key);
        options.putString("weather_location_name", location.name);
        return options;
    }

    private void showAddDialog() {
        final WeatherSpec weatherSpec = Weather.getWeatherSpec();
        final EditText name = new EditText(this);
        name.setHint(R.string.zepp_os_weather_name);
        final EditText key = new EditText(this);
        key.setHint(R.string.zepp_os_weather_key);
        key.setInputType(InputType.TYPE_CLASS_TEXT);

        if (weatherSpec != null) {
            name.setText(weatherSpec.getLocation());
            key.setText(buildLocationKey(weatherSpec));
        }

        final LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        final int padding = (int) (16 * getResources().getDisplayMetrics().density);
        layout.setPadding(padding, padding, padding, padding);
        layout.addView(name);
        layout.addView(key);

        new AlertDialog.Builder(this)
                .setTitle(R.string.zepp_os_weather_add)
                .setView(layout)
                .setPositiveButton(android.R.string.ok, (dialog, which) -> {
                    final String locationName = name.getText().toString().trim();
                    final String locationKey = key.getText().toString().trim();
                    if (locationName.isEmpty() || locationKey.isEmpty()) {
                        Toast.makeText(this, R.string.zepp_os_weather_fields_required, Toast.LENGTH_SHORT).show();
                        return;
                    }
                    final Bundle options = new Bundle();
                    options.putString("weather_location_key", locationKey);
                    options.putString("weather_location_name", locationName);
                    options.putBoolean("weather_location_current", true);
                    GBApplication.deviceService(device).onWeatherLocationAction(options);
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private static String buildLocationKey(final WeatherSpec weatherSpec) {
        return String.format(Locale.ROOT, "%.4f,%.4f,xiaomi_accu:%d",
                weatherSpec.getLatitude(), weatherSpec.getLongitude(),
                weatherSpec.getTimestamp() & 0xFFFFFFFFL);
    }

    private static class Location {
        final String key;
        final String name;

        Location(final String key, final String name) {
            this.key = key;
            this.name = name;
        }
    }
}
