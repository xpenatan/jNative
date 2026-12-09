package com.github.xpenatan.jnative.examples.helloworld;

public final class WebProgram {
    private static int value;

    public static void main(String[] args) throws InterruptedException {
        Thread worker = new Thread(() -> {
            try {
                throw new IllegalArgumentException("42");
            } catch(IllegalArgumentException error) {
                value = Integer.parseInt(error.getMessage());
            }
        });
        worker.start();
        worker.join();
        System.out.println(System.getProperty("os.name") + " worker returned " + value);
    }
}
