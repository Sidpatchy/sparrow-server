package com.sidpatchy.sparrow.server;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.javalin.http.Context;

import java.io.StringWriter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import javax.xml.stream.XMLOutputFactory;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamWriter;

final class Responses {
    static final ObjectMapper JSON = new ObjectMapper();

    static boolean containsMediaCredits(Object value) {
        if (value instanceof Map<?, ?> map) {
            if (map.get("artist") instanceof String || map.get("id") instanceof String
                    && (map.containsKey("name") || map.containsKey("title"))) return true;
            return map.values().stream().anyMatch(Responses::containsMediaCredits);
        }
        return value instanceof List<?> list && list.stream().anyMatch(Responses::containsMediaCredits);
    }

    static void send(Context context, String format, Map<String, ?> payload) throws Exception {
        var envelope = new LinkedHashMap<String, Object>();
        envelope.put("status", payload.containsKey("error") ? "failed" : "ok");
        envelope.put("version", "1.16.1");
        envelope.put("type", "Sparrow");
        envelope.put("serverVersion", "0.1");
        envelope.put("openSubsonic", true);
        envelope.putAll(payload);
        if ("jsonp".equals(format)) {
            String callback = Server.param(context, "callback");
            if (callback == null
                    || !callback.matches(
                            "[A-Za-z_$][A-Za-z0-9_$]*(\\.[A-Za-z_$][A-Za-z0-9_$]*)*")) {
                send(
                        context,
                        "json",
                        Map.of("error", Map.of("code", 10, "message", "Invalid JSONP callback")));
                return;
            }
            context.contentType("application/javascript; charset=utf-8")
                    .result(
                            callback
                                    + "("
                                    + JSON.writeValueAsString(Map.of("subsonic-response", envelope))
                                    + ");");
        } else if ("json".equals(format)) {
            context.contentType("application/json")
                    .result(JSON.writeValueAsBytes(Map.of("subsonic-response", envelope)));
        } else {
            var text = new StringWriter();
            var xml = XMLOutputFactory.newFactory().createXMLStreamWriter(text);
            xml.writeStartElement("subsonic-response");
            xml.writeDefaultNamespace("http://subsonic.org/restapi");
            fields(xml, envelope, false);
            xml.writeEndElement();
            xml.close();
            context.contentType("application/xml; charset=utf-8").result(text.toString());
        }
    }

    private static void fields(XMLStreamWriter xml, Map<?, ?> fields, boolean textValue)
            throws XMLStreamException {
        for (var field : fields.entrySet()) {
            if (textValue && field.getKey().equals("value")) continue;
            if (!(field.getValue() instanceof Map || field.getValue() instanceof List)) {
                xml.writeAttribute(field.getKey().toString(), field.getValue().toString());
            }
        }
        for (var field : fields.entrySet()) {
            String key = field.getKey().toString();
            if (field.getValue() instanceof Map<?, ?> map) {
                element(xml, key, map);
            } else if (field.getValue() instanceof List<?> list) {
                for (Object item : list) element(xml, key, item);
            }
        }
        if (textValue && fields.get("value") != null)
            xml.writeCharacters(fields.get("value").toString());
    }

    private static void element(XMLStreamWriter xml, String name, Object item)
            throws XMLStreamException {
        xml.writeStartElement(name);
        if (item instanceof Map<?, ?> map)
            fields(xml, map, List.of("lyrics", "line", "genre", "cue").contains(name));
        else xml.writeCharacters(item.toString());
        xml.writeEndElement();
    }
}
