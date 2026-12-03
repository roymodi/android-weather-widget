package com.light.weather;

import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.Context;
import android.graphics.Color;
import android.content.Intent;
import android.content.SharedPreferences;
import android.location.Address;
import android.location.Geocoder;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.AsyncTask;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.widget.RemoteViews;

import androidx.work.Constraints;
import androidx.work.ExistingPeriodicWorkPolicy;
import androidx.work.NetworkType;
import androidx.work.PeriodicWorkRequest;
import androidx.work.WorkManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

public class WeatherWidgetProvider extends AppWidgetProvider {
    private static final String TAG = "WeatherWidget";
    private static final String PREFS_NAME = "WeatherWidgetPrefs";
    private static final int CONNECT_TIMEOUT_MS = 10_000;
    private static final int READ_TIMEOUT_MS = 15_000;
    private static final long LOCATION_TIMEOUT_MS = 7_000L;

    private static final String ACTION_REFRESH_WIDGET =
            "com.light.weather.ACTION_REFRESH_WIDGET";
    private static final long TAP_DEBOUNCE_MS = 2_000L;

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent != null && ACTION_REFRESH_WIDGET.equals(intent.getAction())) {
            int widgetId = intent.getIntExtra(
                    AppWidgetManager.EXTRA_APPWIDGET_ID,
                    AppWidgetManager.INVALID_APPWIDGET_ID);
            if (widgetId == AppWidgetManager.INVALID_APPWIDGET_ID) return;

            // A normal tap refreshes immediately. A rapid second tap is treated
            // as the same request so it does not start duplicate GPS/network work.
            SharedPreferences prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            String key = "last_widget_tap_" + widgetId;
            long now = System.currentTimeMillis();
            long previous = prefs.getLong(key, 0L);
            if (previous > 0L && now >= previous && now - previous < TAP_DEBOUNCE_MS) {
                return;
            }
            prefs.edit().putLong(key, now).apply();

            updateWidget(context, AppWidgetManager.getInstance(context), widgetId);
            return;
        }
        super.onReceive(context, intent);
    }


    @Override
    public void onEnabled(Context context) {
        schedulePeriodicRefresh(context);
    }

    @Override
    public void onDisabled(Context context) {
        WorkManager.getInstance(context).cancelUniqueWork("weather_widget_periodic_refresh");
    }

    @Override
    public void onUpdate(Context context, AppWidgetManager appWidgetManager, int[] appWidgetIds) {
        schedulePeriodicRefresh(context);
        for (int appWidgetId : appWidgetIds) {
            updateWidget(context, appWidgetManager, appWidgetId);
        }
    }

    public static void updateWidget(Context context, AppWidgetManager appWidgetManager, int appWidgetId) {
        schedulePeriodicRefresh(context);
        Context appContext = context.getApplicationContext();
        RemoteViews views = createWidgetViews(appContext, appWidgetId);
        SharedPreferences prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);

        String savedCity = prefs.getString("weather_city_" + appWidgetId, null);
        String savedTemp = prefs.getString("weather_temp_" + appWidgetId, null);
        String savedIcon = prefs.getString("weather_icon_" + appWidgetId, null);

        if (savedCity != null && savedTemp != null && savedIcon != null) {
            views.setTextViewText(R.id.tv_city, savedCity);
            views.setTextViewText(R.id.tv_temp, savedTemp);
            views.setTextViewText(R.id.tv_weather_icon, savedIcon);
        } else {
            views.setTextViewText(R.id.tv_city, "Getting weather...");
            views.setTextViewText(R.id.tv_temp, "--°C");
            views.setTextViewText(R.id.tv_weather_icon, "🌤️");
        }

        appWidgetManager.updateAppWidget(appWidgetId, views);

        // A city entered in the widget configuration is an explicit choice;
        // use it instead of silently replacing it with the device GPS location.
        String manualCity = prefs.getString("manual_city_" + appWidgetId, "").trim();
        if (!manualCity.isEmpty()) {
            new FetchWeatherByCityTask(appContext, appWidgetManager, appWidgetId, manualCity).execute();
            return;
        }

        fetchFreshGpsLocation(appContext, appWidgetManager, appWidgetId);
    }

    private static RemoteViews createWidgetViews(Context context, int appWidgetId) {
        RemoteViews views = new RemoteViews(context.getPackageName(), R.layout.widget_layout);
        // Explicitly keep the widget content surface transparent on launchers that honor RemoteViews backgrounds.
        views.setInt(R.id.widget_root, "setBackgroundColor", Color.TRANSPARENT);

        Intent intent = new Intent(context, WeatherWidgetProvider.class);
        // A tap on the widget requests a fresh location and weather lookup.
        intent.setAction(ACTION_REFRESH_WIDGET);
        intent.putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId);

        PendingIntent pendingIntent = PendingIntent.getBroadcast(
                context,
                appWidgetId,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );
        views.setOnClickPendingIntent(R.id.widget_root, pendingIntent);
        return views;
    }

    private static void fetchFreshGpsLocation(Context context, AppWidgetManager appWidgetManager, int appWidgetId) {
        LocationManager locationManager =
                (LocationManager) context.getSystemService(Context.LOCATION_SERVICE);
        if (locationManager == null) {
            fallbackToManualCity(context, appWidgetManager, appWidgetId);
            return;
        }

        try {
            final String[] providers = {
                    LocationManager.NETWORK_PROVIDER,
                    LocationManager.GPS_PROVIDER
            };
            final Handler handler = new Handler(Looper.getMainLooper());
            final boolean[] handled = {false};

            final LocationListener listener = new LocationListener() {
                @Override
                public void onLocationChanged(Location location) {
                    if (handled[0] || location == null) return;
                    handled[0] = true;
                    handler.removeCallbacksAndMessages(this);
                    try {
                        locationManager.removeUpdates(this);
                    } catch (SecurityException ignored) {
                        // Use the location already received.
                    }
                    new FetchWeatherByCoordsTask(
                            context, appWidgetManager, appWidgetId,
                            location.getLatitude(), location.getLongitude()).execute();
                }

                @Override public void onStatusChanged(String provider, int status, Bundle extras) {}
                @Override public void onProviderEnabled(String provider) {}
                @Override public void onProviderDisabled(String provider) {}
            };

            boolean requestedUpdates = false;
            for (String provider : providers) {
                try {
                    if (locationManager.isProviderEnabled(provider)) {
                        locationManager.requestLocationUpdates(
                                provider, 0L, 0f, listener, Looper.getMainLooper());
                        requestedUpdates = true;
                    }
                } catch (SecurityException | IllegalArgumentException e) {
                    // A coarse-only permission may allow NETWORK_PROVIDER but not GPS_PROVIDER.
                    Log.w(TAG, "Location provider unavailable or not permitted: " + provider, e);
                }
            }

            if (!requestedUpdates) {
                Location lastKnown = getLastKnownLocation(locationManager, providers);
                if (lastKnown != null) {
                    new FetchWeatherByCoordsTask(
                            context, appWidgetManager, appWidgetId,
                            lastKnown.getLatitude(), lastKnown.getLongitude()).execute();
                } else {
                    fallbackToManualCity(context, appWidgetManager, appWidgetId);
                }
                return;
            }

            Runnable timeout = new Runnable() {
                @Override
                public void run() {
                    if (handled[0]) return;
                    handled[0] = true;
                    try {
                        locationManager.removeUpdates(listener);
                    } catch (SecurityException ignored) {
                        // Continue with any cached location we can access.
                    }

                    Location lastKnown = getLastKnownLocation(locationManager, providers);
                    if (lastKnown != null) {
                        new FetchWeatherByCoordsTask(
                                context, appWidgetManager, appWidgetId,
                                lastKnown.getLatitude(), lastKnown.getLongitude()).execute();
                    } else {
                        Log.w(TAG, "No fresh or cached location available");
                        fallbackToManualCity(context, appWidgetManager, appWidgetId);
                    }
                }
            };
            handler.postAtTime(timeout, listener,
                    android.os.SystemClock.uptimeMillis() + LOCATION_TIMEOUT_MS);

        } catch (SecurityException e) {
            Log.w(TAG, "Location permission unavailable; trying configured city", e);
            fallbackToManualCity(context, appWidgetManager, appWidgetId);
        } catch (IllegalArgumentException e) {
            Log.w(TAG, "Unable to register location updates; trying cached location", e);
            Location lastKnown = getLastKnownLocation(locationManager,
                    new String[]{LocationManager.NETWORK_PROVIDER, LocationManager.GPS_PROVIDER});
            if (lastKnown != null) {
                new FetchWeatherByCoordsTask(
                        context, appWidgetManager, appWidgetId,
                        lastKnown.getLatitude(), lastKnown.getLongitude()).execute();
            } else {
                fallbackToManualCity(context, appWidgetManager, appWidgetId);
            }
        }
    }

    private static Location getLastKnownLocation(LocationManager locationManager, String[] providers) {
        Location best = null;
        for (String provider : providers) {
            try {
                if (!locationManager.isProviderEnabled(provider)) continue;
                Location candidate = locationManager.getLastKnownLocation(provider);
                if (candidate != null && (best == null
                        || candidate.getTime() > best.getTime())) {
                    best = candidate;
                }
            } catch (SecurityException | IllegalArgumentException e) {
                Log.d(TAG, "Cannot read last-known location from " + provider, e);
            }
        }
        return best;
    }

    private static void fallbackToManualCity(Context context, AppWidgetManager appWidgetManager, int appWidgetId) {
        SharedPreferences prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        String manualCity = prefs.getString("manual_city_" + appWidgetId, "").trim();
        if (!manualCity.isEmpty()) {
            new FetchWeatherByCityTask(context, appWidgetManager, appWidgetId, manualCity).execute();
        }
        // Keep the last successful display when neither location nor manual city is available.
    }

    private static void schedulePeriodicRefresh(Context context) {
        Constraints constraints = new Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build();
        PeriodicWorkRequest request = new PeriodicWorkRequest.Builder(
                WeatherRefreshWorker.class, 30, TimeUnit.MINUTES)
                .setConstraints(constraints)
                .build();
        WorkManager.getInstance(context.getApplicationContext())
                .enqueueUniquePeriodicWork(
                        "weather_widget_periodic_refresh",
                        ExistingPeriodicWorkPolicy.KEEP,
                        request);
    }

    private static void saveLocation(Context context, int widgetId,
                                     double latitude, double longitude, String label) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
                .putString("location_lat_" + widgetId, Double.toString(latitude))
                .putString("location_lon_" + widgetId, Double.toString(longitude))
                .putString("location_label_" + widgetId, label)
                .apply();
    }

    /**
     * Refreshes using coordinates saved while the user was actively configuring or
     * tapping the widget. This avoids requesting background GPS permission.
     */
    public static boolean refreshFromSavedLocation(Context context,
                                                   AppWidgetManager widgetManager,
                                                   int widgetId) {
        Context appContext = context.getApplicationContext();
        SharedPreferences prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        String latText = prefs.getString("location_lat_" + widgetId, null);
        String lonText = prefs.getString("location_lon_" + widgetId, null);
        String label = prefs.getString("location_label_" + widgetId, "My Location");
        String payload = null;

        try {
            if (latText != null && lonText != null) {
                double latitude = Double.parseDouble(latText);
                double longitude = Double.parseDouble(lonText);
                payload = fetchWeatherJson(latitude, longitude, label);
            } else {
                String city = prefs.getString("manual_city_" + widgetId, "").trim();
                if (city.isEmpty()) return true; // No saved location yet; do not retry forever.

                String encodedCity = URLEncoder.encode(city, "UTF-8");
                String geoJson = readHttpResponse(
                        "https://geocoding-api.open-meteo.com/v1/search?name="
                                + encodedCity + "&count=1");
                if (geoJson != null) {
                    JSONObject root = new JSONObject(geoJson);
                    JSONArray results = root.optJSONArray("results");
                    if (results != null && results.length() > 0) {
                        JSONObject location = results.getJSONObject(0);
                        double latitude = location.getDouble("latitude");
                        double longitude = location.getDouble("longitude");
                        label = location.optString("name", city);
                        saveLocation(appContext, widgetId, latitude, longitude, label);
                        payload = fetchWeatherJson(latitude, longitude, label);
                    }
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "Scheduled weather refresh failed", e);
            return false;
        }

        if (payload == null) return false;
        updateUI(appContext, widgetManager, widgetId, payload);
        return true;
    }

    /**
     * Refreshes weather using the latest location acquired by the periodic worker.
     * City geocoding is repeated only after the device moves more than 1 km.
     */
    public static boolean refreshFromCurrentLocation(Context context,
                                                     AppWidgetManager widgetManager,
                                                     int widgetId,
                                                     Location currentLocation) {
        if (currentLocation == null) return false;

        Context appContext = context.getApplicationContext();
        SharedPreferences prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        String label = prefs.getString("location_label_" + widgetId, null);
        String oldLat = prefs.getString("location_lat_" + widgetId, null);
        String oldLon = prefs.getString("location_lon_" + widgetId, null);
        boolean movedSignificantly = true;

        try {
            if (oldLat != null && oldLon != null) {
                Location previous = new Location("saved");
                previous.setLatitude(Double.parseDouble(oldLat));
                previous.setLongitude(Double.parseDouble(oldLon));
                movedSignificantly = previous.distanceTo(currentLocation) >= 1000f;
            }
        } catch (Exception ignored) {
            movedSignificantly = true;
        }

        if (label == null || label.trim().isEmpty() || movedSignificantly) {
            try {
                Geocoder geocoder = new Geocoder(appContext, Locale.getDefault());
                List<Address> addresses = geocoder.getFromLocation(
                        currentLocation.getLatitude(), currentLocation.getLongitude(), 1);
                if (addresses != null && !addresses.isEmpty()) {
                    Address address = addresses.get(0);
                    if (address.getLocality() != null) {
                        label = address.getLocality();
                    } else if (address.getSubAdminArea() != null) {
                        label = address.getSubAdminArea();
                    } else if (address.getAdminArea() != null) {
                        label = address.getAdminArea();
                    }
                }
            } catch (Exception e) {
                Log.w(TAG, "Unable to resolve the new location name", e);
            }
        }

        if (label == null || label.trim().isEmpty()) label = "My Location";

        saveLocation(appContext, widgetId,
                currentLocation.getLatitude(), currentLocation.getLongitude(), label);

        String payload = fetchWeatherJson(
                currentLocation.getLatitude(), currentLocation.getLongitude(), label);
        if (payload == null) return false;

        updateUI(appContext, widgetManager, widgetId, payload);
        return true;
    }

    private static class FetchWeatherByCityTask extends AsyncTask<Void, Void, String> {
        private final Context context;
        private final AppWidgetManager widgetManager;
        private final int widgetId;
        private final String cityName;

        FetchWeatherByCityTask(Context context, AppWidgetManager manager, int id, String city) {
            this.context = context.getApplicationContext();
            this.widgetManager = manager;
            this.widgetId = id;
            this.cityName = city;
        }

        @Override
        protected String doInBackground(Void... ignored) {
            try {
                String encodedCity = URLEncoder.encode(cityName, "UTF-8");
                String geoUrl = "https://geocoding-api.open-meteo.com/v1/search?name="
                        + encodedCity + "&count=1";
                String geoJson = readHttpResponse(geoUrl);
                if (geoJson == null) return null;

                JSONObject root = new JSONObject(geoJson);
                JSONArray results = root.optJSONArray("results");
                if (results == null || results.length() == 0) return null;

                JSONObject location = results.getJSONObject(0);
                double latitude = location.getDouble("latitude");
                double longitude = location.getDouble("longitude");
                String resolvedName = location.optString("name", cityName);
                saveLocation(context, widgetId, latitude, longitude, resolvedName);
                return fetchWeatherJson(latitude, longitude, resolvedName);
            } catch (Exception e) {
                Log.w(TAG, "City weather lookup failed", e);
                return null;
            }
        }

        @Override
        protected void onPostExecute(String result) {
            updateUI(context, widgetManager, widgetId, result);
        }
    }

    private static class FetchWeatherByCoordsTask extends AsyncTask<Void, Void, String> {
        private final Context context;
        private final AppWidgetManager widgetManager;
        private final int widgetId;
        private final double latitude;
        private final double longitude;

        FetchWeatherByCoordsTask(Context context, AppWidgetManager manager, int id,
                                  double latitude, double longitude) {
            this.context = context.getApplicationContext();
            this.widgetManager = manager;
            this.widgetId = id;
            this.latitude = latitude;
            this.longitude = longitude;
        }

        @Override
        protected String doInBackground(Void... ignored) {
            String locationName = "My Location";
            try {
                Geocoder geocoder = new Geocoder(context, Locale.getDefault());
                List<Address> addresses = geocoder.getFromLocation(latitude, longitude, 1);
                if (addresses != null && !addresses.isEmpty()) {
                    Address address = addresses.get(0);
                    if (address.getLocality() != null) {
                        locationName = address.getLocality();
                    } else if (address.getSubAdminArea() != null) {
                        locationName = address.getSubAdminArea();
                    } else if (address.getAdminArea() != null) {
                        locationName = address.getAdminArea();
                    }
                }
            } catch (Exception e) {
                Log.d(TAG, "Reverse geocoding unavailable; using generic location label", e);
            }

            saveLocation(context, widgetId, latitude, longitude, locationName);
            return fetchWeatherJson(latitude, longitude, locationName);
        }

        @Override
        protected void onPostExecute(String result) {
            updateUI(context, widgetManager, widgetId, result);
        }
    }

    private static String fetchWeatherJson(double latitude, double longitude, String label) {
        String apiUrl = "https://api.open-meteo.com/v1/forecast?latitude="
                + latitude + "&longitude=" + longitude + "&current_weather=true";
        String response = readHttpResponse(apiUrl);
        return response == null ? null : label + "|" + response;
    }

    private static String readHttpResponse(String address) {
        HttpURLConnection connection = null;
        try {
            URL url = new URI(address).toURL();
            connection = (HttpURLConnection) url.openConnection();
            connection.setRequestMethod("GET");
            connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
            connection.setReadTimeout(READ_TIMEOUT_MS);
            connection.setUseCaches(false);
            connection.setRequestProperty("Accept", "application/json");

            int status = connection.getResponseCode();
            if (status < 200 || status >= 300) {
                Log.w(TAG, "Weather API returned HTTP " + status);
                return null;
            }

            try (InputStream stream = connection.getInputStream();
                 BufferedReader reader = new BufferedReader(
                         new InputStreamReader(stream, StandardCharsets.UTF_8))) {
                StringBuilder body = new StringBuilder();
                String line;
                while ((line = reader.readLine()) != null) {
                    body.append(line);
                }
                return body.toString();
            }
        } catch (Exception e) {
            Log.w(TAG, "HTTP request failed", e);
            return null;
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    // Approximate lunar phase using the known new-moon reference of 2000-01-06 18:14 UTC.
    // Eight sectors provide the familiar emoji sequence from new moon to full moon and back.
    private static String getMoonPhaseEmoji() {
        final double synodicMonthDays = 29.530588853;
        final double knownNewMoonMillis = 947182440000.0;
        double daysSinceReference = (System.currentTimeMillis() - knownNewMoonMillis) / 86400000.0;
        double phase = (daysSinceReference / synodicMonthDays) % 1.0;
        if (phase < 0) phase += 1.0;

        int phaseIndex = (int) Math.floor(phase * 8.0 + 0.5) % 8;
        switch (phaseIndex) {
            case 0: return "🌑"; // New Moon / Amavasya
            case 1: return "🌒"; // Waxing Crescent
            case 2: return "🌓"; // First Quarter / Half Moon
            case 3: return "🌔"; // Waxing Gibbous
            case 4: return "🌕"; // Full Moon / Purnima
            case 5: return "🌖"; // Waning Gibbous
            case 6: return "🌗"; // Last Quarter / Half Moon
            default: return "🌘"; // Waning Crescent
        }
    }

    private static String weatherEmoji(int code, boolean isDay) {
        if (code == 0) return isDay ? "☀️" : getMoonPhaseEmoji();
        if (code >= 1 && code <= 3) return "☁️";
        if (code == 45 || code == 48) return "🌫️";
        if ((code >= 51 && code <= 57) || (code >= 61 && code <= 67)
                || (code >= 80 && code <= 82)) return "🌧️";
        if ((code >= 71 && code <= 77) || code == 85 || code == 86) return "❄️";
        if (code == 95 || code == 96 || code == 99) return "⛈️";
        return "🌤️";
    }

    private static void updateUI(Context context, AppWidgetManager widgetManager, int widgetId, String payload) {
        // A failed request never replaces the last successful weather with an "Offline" value.
        if (payload == null) return;
        int separator = payload.indexOf('|');
        if (separator <= 0 || separator == payload.length() - 1) return;

        try {
            String locationName = payload.substring(0, separator).trim();
            if (locationName.isEmpty()) return;

            JSONObject root = new JSONObject(payload.substring(separator + 1));
            JSONObject current = root.optJSONObject("current_weather");
            if (current == null || !current.has("temperature") || !current.has("weathercode")) {
                Log.w(TAG, "Weather response did not contain current weather fields");
                return;
            }

            double temp = current.getDouble("temperature");
            int weatherCode = current.getInt("weathercode");
            if (Double.isNaN(temp) || Double.isInfinite(temp)) return;

            String temperature = String.format(Locale.getDefault(), "%.1f°C", temp);
            boolean isDay = current.optInt("is_day", 1) == 1;
            String emoji = weatherEmoji(weatherCode, isDay);

            SharedPreferences prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            String latitudeText = prefs.getString("location_lat_" + widgetId, null);
            String longitudeText = prefs.getString("location_lon_" + widgetId, null);
            if (latitudeText != null && longitudeText != null) {
                try {
                    double latitude = Double.parseDouble(latitudeText);
                    double longitude = Double.parseDouble(longitudeText);
                    String eclipseEmoji = EclipseCalculator.getVisibleEclipseEmoji(
                            latitude, longitude, System.currentTimeMillis());
                    if (eclipseEmoji != null) emoji = eclipseEmoji;
                } catch (NumberFormatException ignored) {
                    // Keep the regular weather icon if saved coordinates are invalid.
                }
            }
            prefs.edit()
                    .putString("weather_city_" + widgetId, locationName)
                    .putString("weather_temp_" + widgetId, temperature)
                    .putString("weather_icon_" + widgetId, emoji)
                    .apply();

            RemoteViews views = createWidgetViews(context, widgetId);
            views.setTextViewText(R.id.tv_city, locationName);
            views.setTextViewText(R.id.tv_temp, temperature);
            views.setTextViewText(R.id.tv_weather_icon, emoji);
            widgetManager.updateAppWidget(widgetId, views);
        } catch (Exception e) {
            Log.w(TAG, "Unable to parse weather response; preserving cached weather", e);
        }
    }
}
