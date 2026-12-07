package com.agroprecision.service;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;

import com.fasterxml.jackson.databind.JsonNode;

@Service
public class WeatherAutomationService {

    private static final Logger log =
            LoggerFactory.getLogger(WeatherAutomationService.class);

    private final JdbcTemplate db;
    private final RestClient restClient = RestClient.create();

    public WeatherAutomationService(JdbcTemplate db) {
        this.db = db;
    }

    // Save a fresh observation for every farm at startup and every 30 minutes.
    @Scheduled(
        fixedDelay = 30 * 60 * 1000,
        initialDelay = 15 * 1000
    )
    public void updateAllFarmWeather() {

        List<Map<String, Object>> farms = db.queryForList(
            "SELECT id, latitude, longitude FROM farms " +
            "WHERE latitude IS NOT NULL AND longitude IS NOT NULL"
        );

        for (Map<String, Object> farm : farms) {
            String farmId = farm.get("id").toString();

            try {
                double latitude =
                    ((Number) farm.get("latitude")).doubleValue();

                double longitude =
                    ((Number) farm.get("longitude")).doubleValue();

                fetchAndSave(farmId, latitude, longitude);

            } catch (Exception e) {
                log.error("Weather update failed for farm {}: {}",
                        farmId, e.getMessage(), e);
            }
        }
    }

    private void fetchAndSave(
            String farmId, double latitude, double longitude) {

        JsonNode response = restClient.get()
            .uri(uriBuilder -> uriBuilder
                .scheme("https")
                .host("api.open-meteo.com")
                .path("/v1/forecast")
                .queryParam("latitude", latitude)
                .queryParam("longitude", longitude)
                .queryParam("current",
                    "temperature_2m,relative_humidity_2m,precipitation,wind_speed_10m,weather_code")
                .queryParam("timezone", "auto")
                .build())
            .retrieve()
            .body(JsonNode.class);

        if (response == null || response.path("current").isMissingNode()) {
            throw new IllegalStateException("Empty weather API response");
        }

        JsonNode current = response.path("current");

        double temperature =
            current.path("temperature_2m").asDouble();

        double humidity =
            current.path("relative_humidity_2m").asDouble();

        double rainfall =
            current.path("precipitation").asDouble();

        double wind =
            current.path("wind_speed_10m").asDouble();

        int weatherCode =
            current.path("weather_code").asInt();

        String condition = getCondition(weatherCode);

        // Open-Meteo returns current.time in the farm's local timezone.
        String recordedTime = current.path("time").asText();
        if (recordedTime.length() < 10) {
            throw new IllegalStateException("Weather API returned an invalid observation time");
        }
        LocalDate recordedOn = LocalDate.parse(recordedTime.substring(0, 10));

        // Insert each run as a new observation; do not overwrite earlier readings.
        db.update(
            "INSERT INTO weather_records " +
            "(id, farm_id, recorded_on, temperature_c, humidity_pct, " +
            "rainfall_mm, wind_kmh, `condition`) " +
            "VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
            UUID.randomUUID().toString(), farmId, recordedOn,
            temperature, humidity, rainfall, wind, condition
        );

        log.info("Weather observation saved for farm {} at {}",
                farmId, recordedTime);
    }

    private String getCondition(int code) {

        if (code == 0) return "Sunny";
        if (code <= 3) return "Partly cloudy";
        if (code <= 48) return "Foggy";
        if (code <= 67) return "Rain";
        if (code <= 77) return "Snow";
        if (code <= 82) return "Rain showers";
        if (code <= 86) return "Snow showers";
        if (code >= 95) return "Thunderstorm";

        return "Cloudy";
    }
}
