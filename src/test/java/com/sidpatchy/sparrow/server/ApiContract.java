package com.sidpatchy.sparrow.server;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.HashMap;
import java.util.Map;

final class ApiContract {
    private static final JsonNode DOCUMENT = load();
    private static final SchemaRegistry REGISTRY =
            SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12);
    private static final Map<String, Schema> SCHEMAS = new HashMap<>();

    private static JsonNode load() {
        try (var input = ApiContract.class.getResourceAsStream("/openapi.yaml")) {
            assertNotNull(input, "The distribution must include the API contract");
            return new ObjectMapper(new YAMLFactory()).readTree(input);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static void validate(String method, String verb, JsonNode body) {
        validatePath("/rest/" + method, verb, 200, body);
    }

    static void validatePath(String path, String verb, int status, JsonNode body) {
        var operation = DOCUMENT.path("paths").path(path).path(verb);
        assertFalse(operation.isMissingNode(), "Undocumented operation: " + verb + " " + path);
        var schema =
                SCHEMAS.computeIfAbsent(
                        verb + ":" + path + ":" + status,
                        unused -> {
                            JsonNode response =
                                    operation.path("responses").path(Integer.toString(status));
                            if (response.has("$ref"))
                                response =
                                        DOCUMENT.at(
                                                response.required("$ref").asText().substring(1));
                            var root = Responses.JSON.createObjectNode();
                            // Preserve the document-local component references used by the
                            // response.
                            root.set("components", DOCUMENT.path("components"));
                            root.set(
                                    "allOf",
                                    Responses.JSON
                                            .createArrayNode()
                                            .add(
                                                    response.path("content")
                                                            .path("application/json")
                                                            .required("schema")));
                            return REGISTRY.getSchema(root);
                        });
        var errors = schema.validate(body);
        assertTrue(errors.isEmpty(), () -> path + ": " + errors);
    }

    static void requireOperation(String method, String verb) {
        assertFalse(
                DOCUMENT.path("paths").path("/rest/" + method).path(verb).isMissingNode(),
                "Missing contract for " + method + " " + verb);
    }
}
