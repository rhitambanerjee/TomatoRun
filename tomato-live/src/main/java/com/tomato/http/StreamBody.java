package com.tomato.http;

import java.io.IOException;
import java.io.OutputStream;

/** Long-lived response body (SSE). Runs on the request's virtual thread until it returns or the client disconnects. */
@FunctionalInterface
public interface StreamBody {
    void write(OutputStream out) throws IOException, InterruptedException;
}
