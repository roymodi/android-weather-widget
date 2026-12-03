package com.light.weather;

import io.github.cosinekitty.astronomy.Aberration;
import io.github.cosinekitty.astronomy.Astronomy;
import io.github.cosinekitty.astronomy.Body;
import io.github.cosinekitty.astronomy.EquatorEpoch;
import io.github.cosinekitty.astronomy.EclipseKind;
import io.github.cosinekitty.astronomy.Equatorial;
import io.github.cosinekitty.astronomy.LocalSolarEclipseInfo;
import io.github.cosinekitty.astronomy.LunarEclipseInfo;
import io.github.cosinekitty.astronomy.Observer;
import io.github.cosinekitty.astronomy.Refraction;
import io.github.cosinekitty.astronomy.Time;
import io.github.cosinekitty.astronomy.Topocentric;

/**
 * Calculates eclipse visibility for the saved observer coordinates.
 * Solar eclipses are local to the observer. Lunar eclipses are global events,
 * but are displayed only while the Moon is above that observer's horizon.
 */
public final class EclipseCalculator {
    private static final long ONE_DAY_MS = 24L * 60L * 60L * 1000L;

    private EclipseCalculator() {}

    public static String getMoonPhaseEmoji(long nowMillis) {
        double phase = Astronomy.moonPhase(Time.fromMillisecondsSince1970(nowMillis));
        int phaseIndex = ((int) Math.floor(phase / 45.0 + 0.5)) % 8;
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

    public static String getVisibleEclipseEmoji(double latitude, double longitude, long nowMillis) {
        if (!Double.isFinite(latitude) || !Double.isFinite(longitude)
                || latitude < -90.0 || latitude > 90.0
                || longitude < -180.0 || longitude > 180.0) {
            return null;
        }

        try {
            Observer observer = new Observer(latitude, longitude, 0.0);
            Time now = Time.fromMillisecondsSince1970(nowMillis);
            Time searchStart = Time.fromMillisecondsSince1970(nowMillis - ONE_DAY_MS);

            // A local solar eclipse is relevant only during its local partial phase
            // and while the Sun is currently above the observer's horizon.
            LocalSolarEclipseInfo solar = Astronomy.searchLocalSolarEclipse(searchStart, observer);
            long solarStart = solar.getPartialBegin().getTime().toMillisecondsSince1970();
            long solarEnd = solar.getPartialEnd().getTime().toMillisecondsSince1970();
            if (nowMillis >= solarStart && nowMillis <= solarEnd
                    && isBodyAboveHorizon(Body.Sun, now, observer)) {
                return "🌑☀️";
            }

            // Check the active lunar-eclipse phase. Penumbral events use their
            // longer penumbral duration; partial/total events use the umbral phase.
            LunarEclipseInfo lunar = Astronomy.searchLunarEclipse(searchStart);
            long peak = lunar.getPeak().toMillisecondsSince1970();
            double halfDurationMinutes = lunar.getKind() == EclipseKind.Penumbral
                    ? lunar.getSdPenum() : lunar.getSdPartial();
            long halfDuration = Math.round(halfDurationMinutes * 60_000.0);
            long lunarStart = peak - halfDuration;
            long lunarEnd = peak + halfDuration;
            if (nowMillis >= lunarStart && nowMillis <= lunarEnd
                    && isBodyAboveHorizon(Body.Moon, now, observer)) {
                return "🌕🌑";
            }
        } catch (Exception ignored) {
            // If astronomy data cannot be calculated, keep the normal weather icon.
        }
        return null;
    }

    private static boolean isBodyAboveHorizon(Body body, Time time, Observer observer) {
        Equatorial equatorial = Astronomy.equator(
                body, time, observer, EquatorEpoch.OfDate, Aberration.Corrected);
        Topocentric horizontal = Astronomy.horizon(
                time, observer, equatorial.getRa(), equatorial.getDec(), Refraction.Normal);
        return horizontal.getAltitude() > 0.0;
    }
}
