package com.resumeai.service;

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
            .version(HttpClient.Version.HTTP_2)
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    private final ObjectMapper mapper;

    @Value("${NVIDIA_API_KEY:}")
    private String apiKey;

    @Value("${nvidia.api.url:https://integrate.api.nvidia.com/v1/chat/completions}")
    private String apiUrl;

    @Value("${nvidia.model:nvidia/nemotron-3.5-super-vl-120b-a12b}")
    private String model;

    @Value("${nvidia.reasoning-effort:none}")
    private String reasoningEffort;

    @Value("${nvidia.max-tokens:8192}")
    private int maxTokens;

    public GroqService(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    public JsonNode chatJson(String systemPrompt,
                             String userPrompt,
                             double temperature) {

        if (apiKey == null || apiKey.isBlank()) {

            log.error("NVIDIA_API_KEY is missing");

            throw new ResponseStatusException(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "NVIDIA AI is not configured."
            );
        }

        try {

            ObjectNode body = mapper.createObjectNode();

            body.put("model", model);
            body.put("temperature", temperature);
            body.put("max_tokens", maxTokens);
            body.put("stream", false);
            body.put("reasoning_effort", reasoningEffort);

            body.putObject("response_format")
                    .put("type", "json_object");

            ArrayNode messages = body.putArray("messages");

            messages.addObject()
                    .put("role", "system")
                    .put("content", systemPrompt
                            + "\nReturn only a complete valid JSON object."
                            + "\nDo not include Markdown or code fences."
                            + "\nKeep responses concise."
                            + "\nAvoid repetitive explanations."
                            + "\nInclude all required JSON fields.");

            messages.addObject()
                    .put("role", "user")
                    .put("content", userPrompt);

            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(apiUrl))
                    .timeout(Duration.ofSeconds(120))
                    .header("Authorization",
                            "Bearer " + apiKey.strip())
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(
                            mapper.writeValueAsString(body)))
                    .build();

            long start = System.currentTimeMillis();

            HttpResponse<String> response = http.send(
                    request,
                    HttpResponse.BodyHandlers.ofString()
            );

            int status = response.statusCode();

            log.info("NVIDIA [{}] responded {} in {} ms",
                    model,
                    status,
                    System.currentTimeMillis() - start);

            if (status == 429) {

                throw new ResponseStatusException(
                        HttpStatus.TOO_MANY_REQUESTS,
                        "AI is busy. Please try again later."
                );
            }

            if (status == 401 || status == 403) {

                throw new ResponseStatusException(
                        HttpStatus.BAD_GATEWAY,
                        "NVIDIA API authentication failed."
                );
            }

            if (status == 400) {

                throw new ResponseStatusException(
                        HttpStatus.BAD_GATEWAY,
                        "NVIDIA rejected the AI request."
                );
            }

            if (status != 200) {

                throw new ResponseStatusException(
                        HttpStatus.BAD_GATEWAY,
                        "NVIDIA AI returned an error: " + status
                );
            }

            JsonNode root = mapper.readTree(response.body());

            if (root == null) {

                throw new ResponseStatusException(
                        HttpStatus.BAD_GATEWAY,
                        "Empty response from NVIDIA."
                );
            }

            JsonNode choice = root.path("choices").path(0);

            String finishReason = choice
                    .path("finish_reason")
                    .asText("");

            int completionTokens = root
                    .path("usage")
                    .path("completion_tokens")
                    .asInt(0);

            log.info("Finish reason: {}, Tokens used: {}",
                    finishReason,
                    completionTokens);

            if ("length".equals(finishReason)) {

                log.warn("NVIDIA reached token limit: {}",
                        maxTokens);

                throw new ResponseStatusException(
                        HttpStatus.BAD_GATEWAY,
                        "AI response exceeded the token limit. "
                                + "Please try a shorter input."
                );
            }

            String content = choice
                    .path("message")
                    .path("content")
                    .asText("");

            if (content.isBlank()) {

                throw new ResponseStatusException(
                        HttpStatus.BAD_GATEWAY,
                        "NVIDIA returned an empty response."
                );
            }

            String json = extractJson(content);

            JsonNode result = mapper.readTree(json);

            if (result == null || !result.isObject()) {

                throw new ResponseStatusException(
                        HttpStatus.BAD_GATEWAY,
                        "Invalid AI response format."
                );
            }

            return result;

        } catch (ResponseStatusException e) {

            throw e;

        } catch (HttpTimeoutException e) {

            log.error("NVIDIA API request timed out");

            throw new ResponseStatusException(
                    HttpStatus.GATEWAY_TIMEOUT,
                    "AI request timed out. Please try again."
            );

        } catch (InterruptedException e) {

            Thread.currentThread().interrupt();

            throw new ResponseStatusException(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "AI request was interrupted."
            );

        } catch (IOException e) {

            log.error("NVIDIA request failed: {}",
                    e.getClass().getSimpleName());

            throw new ResponseStatusException(
                    HttpStatus.BAD_GATEWAY,
                    "Unable to process the AI response."
            );
        }
    }

    private String extractJson(String content) {

        int a = content.indexOf('{');
        int b = content.lastIndexOf('}');

        if (a >= 0 && b > a) {
            return content.substring(a, b + 1);
        }

        return content;
    }
}
