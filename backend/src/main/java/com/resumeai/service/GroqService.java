package com.resumeai.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;

@Service
public class GroqService {

    private static final Logger log =
            LoggerFactory.getLogger(GroqService.class);

    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    private final ObjectMapper mapper;

    @Value("${nvidia.api.key:}")
    private String apiKey;

    @Value("${nvidia.api.url}")
    private String apiUrl;

    @Value("${nvidia.model}")
    private String model;

    @Value("${nvidia.reasoning-effort:low}")
    private String reasoningEffort;

    public GroqService(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    public JsonNode chatJson(String systemPrompt,
                             String userPrompt,
                             double temperature) {

        if (apiKey == null || apiKey.isBlank()
                || apiKey.contains("PASTE_YOUR")) {

            log.error("NVIDIA_API_KEY is missing");

            throw new ResponseStatusException(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "AI is not configured. Please contact the administrator."
            );
        }

        ObjectNode body = mapper.createObjectNode();

        body.put("model", model);
        body.put("temperature", temperature);
        body.put("max_tokens", 3500);
        body.put("stream", false);
        body.put("reasoning_effort", reasoningEffort);

        body.putObject("response_format")
                .put("type", "json_object");

        ArrayNode messages = body.putArray("messages");

        messages.addObject()
                .put("role", "system")
                .put("content", systemPrompt
                        + "\nReturn exactly one valid JSON object without Markdown.");

        messages.addObject()
                .put("role", "user")
                .put("content", userPrompt);

        try {

            HttpRequest request = HttpRequest.newBuilder(
                            URI.create(apiUrl))
                    .timeout(Duration.ofSeconds(60))
                    .header("Authorization",
                            "Bearer " + apiKey.strip())
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(
                            mapper.writeValueAsString(body)))
                    .build();

            long start = System.nanoTime();

            HttpResponse<String> response = http.send(
                    request,
                    HttpResponse.BodyHandlers.ofString()
            );

            int status = response.statusCode();

            log.info("NVIDIA [{}] HTTP {} in {} ms",
                    model,
                    status,
                    (System.nanoTime() - start) / 1_000_000);

            if (status == 429) {

                throw new ResponseStatusException(
                        HttpStatus.TOO_MANY_REQUESTS,
                        "AI request limit reached. Please try again later."
                );
            }

            if (status == 401 || status == 403) {

                log.error("Check NVIDIA_API_KEY and model access");

                throw new ResponseStatusException(
                        HttpStatus.BAD_GATEWAY,
                        "The AI service could not authenticate."
                );
            }

            if (status != 200) {

                throw new ResponseStatusException(
                        HttpStatus.BAD_GATEWAY,
                        "AI service returned HTTP " + status
                                + ". Please try again later."
                );
            }

            return parseResponse(response.body());

        } catch (HttpTimeoutException e) {

            throw new ResponseStatusException(
                    HttpStatus.GATEWAY_TIMEOUT,
                    "AI request timed out. Please try again."
            );

        } catch (JsonProcessingException e) {

            throw invalidResponse();

        } catch (InterruptedException e) {

            Thread.currentThread().interrupt();

            throw new ResponseStatusException(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "AI request interrupted. Please try again."
            );

        } catch (IOException e) {

            log.warn("NVIDIA connection failed ({})",
                    e.getClass().getSimpleName());

            throw new ResponseStatusException(
                    HttpStatus.BAD_GATEWAY,
                    "Could not reach the AI service. Please try again."
            );
        }
    }

    private JsonNode parseResponse(String body)
            throws JsonProcessingException {

        JsonNode root = mapper.readTree(body);

        if (root == null) {
            throw invalidResponse();
        }

        JsonNode choice = root.path("choices").path(0);

        if ("length".equals(choice.path("finish_reason").asText())) {

            throw new ResponseStatusException(
                    HttpStatus.BAD_GATEWAY,
                    "AI output was cut off. Please try a shorter input."
            );
        }

        String content = choice.path("message")
                .path("content")
                .asText("")
                .strip();

        if (content.startsWith("```")
                && content.endsWith("```")
                && content.length() >= 6) {

            content = content.substring(
                    3, content.length() - 3
            ).strip();

            if (content.regionMatches(true, 0, "json", 0, 4)) {
                content = content.substring(4).strip();
            }
        }

        JsonNode result = mapper.readerFor(JsonNode.class)
                .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .readValue(content);

        if (result == null || !result.isObject()) {
            throw invalidResponse();
        }

        return result;
    }

    private ResponseStatusException invalidResponse() {

        return new ResponseStatusException(
                HttpStatus.BAD_GATEWAY,
                "The AI returned an invalid JSON response. Please try again."
        );
    }
}
