package com.agroprecision.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.math.RoundingMode;
import java.util.List;
import java.util.UUID;

/**
 * Fetches the previous day's observed weather and stores one record per
 * farm/day.
 */
@Service
public class WeatherAutomationService {
    private static final Logger log = LoggerFactory.getLogger(WeatherAutomationService.class);
    private static final ZoneId INDIA_ZONE = ZoneId.of("Asia/Kolkata");
    private static final String OPEN_METEO_FORECAST_URL = "https://api.open-meteo.com/v1/forecast";

    private final JdbcTemplate db;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;

    public WeatherAutomationService(JdbcTemplate db, ObjectMapper objectMapper) {
        this.db = db;
        this.objectMapper = objectMapper;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .build();
    }

    /**
     * Run once after startup so the previous day is recorded even if the app starts
     * after 6:15 AM.
     */
    @EventListener(ApplicationReadyEvent.class)
    public void recordAfterStartup() {
        recordPreviousDayWeather();
    }

    /**
     * Recheck farms every 15 minutes so newly added farms are recorded without
     * waiting until the next day.
     */
    @Scheduled(fixedDelay = 15 * 60 * 1000L, initialDelay = 15 * 60 * 1000L)
    public void recordDailyWeather() {
        recordPreviousDayWeather();
    }

    public void recordPreviousDayWeather() {
        LocalDate weatherDate = LocalDate.now(INDIA_ZONE).minusDays(1);
        List<FarmCoordinates> farms;
        try {
            farms = db.query(
                    "SELECT id, latitude, longitude FROM farms " +
                            "WHERE latitude IS NOT NULL AND longitude IS NOT NULL",
                    (rs, rowNum) -> new FarmCoordinates(
                            rs.getString("id"),
                            rs.getBigDecimal("latitude"),
                            rs.getBigDecimal("longitude")));
        } catch (Exception ex) {
            log.error("Could not load farms for automatic weather recording", ex);
            return;
        }

        if (farms.isEmpty()) {
            log.info("Weather automation: no farms with coordinates were found");
            return;
        }

        int saved = 0;
        int skipped = 0;
        for (FarmCoordinates farm : farms) {
            try {
                if (recordExists(farm.id(), weatherDate)) {
                    skipped++;
                    continue;
                }

                WeatherReading reading = fetchWeather(farm, weatherDate);
                if (reading == null || reading.temperatureC() == null) {
                    log.warn("Weather automation: no usable weather data for farm {} on {}", farm.id(), weatherDate);
                    skipped++;
                    continue;
                }

                db.update(
                        "INSERT INTO weather_records " +
                                "(id, farm_id, recorded_on, temperature_c, humidity_pct, rainfall_mm, wind_kmh, `condition`) "
                                +
                                "SELECT ?, ?, ?, ?, ?, ?, ?, ? " +
                                "WHERE NOT EXISTS (SELECT 1 FROM weather_records WHERE farm_id = ? AND recorded_on = ?)",
                        UUID.randomUUID().toString(), farm.id(), weatherDate,
                        reading.temperatureC(), reading.humidityPct(), reading.rainfallMm(),
                        reading.windKmh(), reading.condition(), farm.id(), weatherDate);
                saved++;
            } catch (Exception ex) {
                // One farm's API/database issue must not prevent processing the remaining
                // farms.
                log.warn("Weather automation failed for farm {}: {}", farm.id(), ex.getMessage());
            }
        }

        log.info("Weather automation completed for {}: {} record(s) saved, {} farm(s) skipped", weatherDate, saved,
                skipped);
    }

    private boolean recordExists(String farmId, LocalDate date) {
        Integer count = db.queryForObject(
                "SELECT COUNT(*) FROM weather_records WHERE farm_id = ? AND recorded_on = ?",
                Integer.class, farmId, date);
        return count != null && count > 0;
    }

    private WeatherReading fetchWeather(FarmCoordinates farm, LocalDate date) throws IOException, InterruptedException {
        // Request yesterday's hourly values. Aggregating the 24 hourly readings avoids
        // depending on delayed historical reanalysis data for a recent daily record.
        String url = OPEN_METEO_FORECAST_URL
                + "?latitude=" + farm.latitude().toPlainString()
                + "&longitude=" + farm.longitude().toPlainString()
                + "&hourly=temperature_2m,relative_humidity_2m,precipitation,wind_speed_10m,weather_code"
                + "&past_days=1&forecast_days=1"
                + "&timezone=Asia%2FKolkata"
                + "&temperature_unit=celsius&wind_speed_unit=kmh&precipitation_unit=mm";

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(25))
                .header("Accept", "application/json")
                .header("User-Agent", "AgroPrecision-WeatherAutomation/1.0")
                .GET()
                .build();

        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new IOException("Open-Meteo returned HTTP " + response.statusCode());
        }

        JsonNode root = objectMapper.readTree(response.body());
        if (root.path("error").asBoolean(false)) {
            throw new IOException(root.path("reason").asText("Open-Meteo API error"));
        }

        JsonNode hourly = root.path("hourly");
        JsonNode times = hourly.path("time");
        if (!hourly.isObject() || !times.isArray()) {
            return null;
        }

        BigDecimal temperatureTotal = BigDecimal.ZERO;
        BigDecimal humidityTotal = BigDecimal.ZERO;
        BigDecimal rainfallTotal = BigDecimal.ZERO;
        BigDecimal maximumWind = null;
        int temperatureCount = 0;
        int humidityCount = 0;
        Integer selectedWeatherCode = null;
        int selectedSeverity = -1;

        JsonNode temperatures = hourly.path("temperature_2m");
        JsonNode humidities = hourly.path("relative_humidity_2m");
        JsonNode rainfalls = hourly.path("precipitation");
        JsonNode winds = hourly.path("wind_speed_10m");
        JsonNode weatherCodes = hourly.path("weather_code");

        for (int i = 0; i < times.size(); i++) {
            String timestamp = times.get(i).asText();
            if (!timestamp.startsWith(date.toString())) {
                continue;
            }

            if (hasNumber(temperatures, i)) {
                temperatureTotal = temperatureTotal.add(BigDecimal.valueOf(temperatures.get(i).asDouble()));
                temperatureCount++;
            }
            if (hasNumber(humidities, i)) {
                humidityTotal = humidityTotal.add(BigDecimal.valueOf(humidities.get(i).asDouble()));
                humidityCount++;
            }
            if (hasNumber(rainfalls, i)) {
                rainfallTotal = rainfallTotal.add(BigDecimal.valueOf(rainfalls.get(i).asDouble()));
            }
            if (hasNumber(winds, i)) {
                BigDecimal wind = BigDecimal.valueOf(winds.get(i).asDouble());
                if (maximumWind == null || wind.compareTo(maximumWind) > 0) {
                    maximumWind = wind;
                }
            }
            if (hasNumber(weatherCodes, i)) {
                int code = weatherCodes.get(i).asInt();
                int severity = weatherSeverity(code);
                if (severity > selectedSeverity) {
                    selectedSeverity = severity;
                    selectedWeatherCode = code;
                }
            }
        }

        if (temperatureCount == 0) {
            return null;
        }

        BigDecimal averageTemperature = temperatureTotal.divide(
                BigDecimal.valueOf(temperatureCount), 2, RoundingMode.HALF_UP);
        BigDecimal averageHumidity = humidityCount == 0 ? null
                : humidityTotal.divide(
                        BigDecimal.valueOf(humidityCount), 2, RoundingMode.HALF_UP);
        String condition = selectedWeatherCode == null ? "Unknown" : describeWeatherCode(selectedWeatherCode);

        return new WeatherReading(averageTemperature, averageHumidity, rainfallTotal,
                maximumWind, condition);
    }

    private boolean hasNumber(JsonNode values, int index) {
        return values.isArray() && index < values.size() && values.get(index).isNumber();
    }

    private int weatherSeverity(int code) {
        return switch (code) {
            case 0 -> 0;
            case 1, 2, 3 -> 1;
            case 45, 48 -> 2;
            case 51, 53, 55, 56, 57 -> 3;
            case 61, 63, 65, 66, 67, 80, 81, 82 -> 4;
            case 71, 73, 75, 77, 85, 86 -> 5;
            case 95, 96, 99 -> 6;
            default -> 0;
        };
    }

    private String describeWeatherCode(int code) {
        return switch (code) {
            case 0 -> "Clear sky";
            case 1 -> "Mainly clear";
            case 2 -> "Partly cloudy";
            case 3 -> "Overcast";
            case 45, 48 -> "Fog";
            case 51, 53, 55 -> "Drizzle";
            case 56, 57 -> "Freezing drizzle";
            case 61, 63, 65 -> "Rain";
            case 66, 67 -> "Freezing rain";
            case 71, 73, 75 -> "Snowfall";
            case 77 -> "Snow grains";
            case 80, 81, 82 -> "Rain showers";
            case 85, 86 -> "Snow showers";
            case 95 -> "Thunderstorm";
            case 96, 99 -> "Thunderstorm with hail";
            default -> "Unknown";
        };
    }

    private record FarmCoordinates(String id, BigDecimal latitude, BigDecimal longitude) {
    }

    private record WeatherReading(BigDecimal temperatureC, BigDecimal humidityPct,
            BigDecimal rainfallMm, BigDecimal windKmh, String condition) {
    }
}
