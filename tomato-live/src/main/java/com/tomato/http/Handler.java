package com.tomato.http;

@FunctionalInterface
public interface Handler {
    Res handle(Req req) throws Exception;
}
