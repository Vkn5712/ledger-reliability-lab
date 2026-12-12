package com.vknair.ledger;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/** One JSON object per line on stdout, so log tools can filter by field instead of by regex. */
final class JsonLog {

    private static final ObjectMapper JSON = new ObjectMapper();

    private JsonLog() {
    }

    static void info(String event, Object... fields) {
        write("info", event, fields);
    }

    static void warn(String event, Object... fields) {
        write("warn", event, fields);
    }

    static void error(String event, Object... fields) {
        write("error", event, fields);
    }

    /** {@code fields} alternates names and values: {@code "status", 200, "route", "/transfers"}. */
    private static void write(String level, String event, Object... fields) {
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("ts", Instant.now().toString());
        line.put("level", level);
        line.put("event", event);
        for (int i = 0; i + 1 < fields.length; i += 2) {
            line.put(String.valueOf(fields[i]), fields[i + 1]);
        }
        try {
            System.out.println(JSON.writeValueAsString(line));
        } catch (JsonProcessingException e) {
            System.out.println("{\"level\":\"error\",\"event\":\"log_failed\"}");
        }
    }
}
