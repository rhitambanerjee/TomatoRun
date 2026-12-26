package com.tomato;

public final class Main {
    public static void main(String[] args) throws Exception {
        App app = new App(Config.fromEnv());
        app.start();
        Runtime.getRuntime().addShutdownHook(new Thread(app::stop));
        Thread.currentThread().join();
    }
}
