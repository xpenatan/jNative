package com.github.xpenatan.jnative.tests;

/** A worker that catches a Java exception and returns a result to the main thread. */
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
