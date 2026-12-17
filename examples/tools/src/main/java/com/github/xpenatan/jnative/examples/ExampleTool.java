package com.github.xpenatan.jnative.examples;

/** Shared Gradle entry point for host-side build and verification tools. */
public interface ExampleTool {
    void run(String[] args) throws Exception;

    static void main(String[] args) throws Exception {
        String tool = System.getProperty("jnative.exampleTool");
        Class.forName(tool).asSubclass(ExampleTool.class).getConstructor().newInstance().run(args);
    }
}
