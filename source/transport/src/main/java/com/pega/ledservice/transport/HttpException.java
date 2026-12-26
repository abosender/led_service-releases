package com.pega.ledservice.transport;

import org.json.JSONObject;

import java.io.IOException;

/** Non-200 response from the LED API. Carries the parsed JSON error body. */
public class HttpException extends IOException {
    public final int status;
    public final JSONObject body;

    public HttpException(int status, JSONObject body) {
        super("LED HTTP " + status + ": " + messageOf(body));
        this.status = status;
        this.body = body;
    }

    private static String messageOf(JSONObject body) {
        if (body == null) return "";
        JSONObject error = body.optJSONObject("error");
        return error == null ? body.toString() : error.optString("message", "");
    }
}
