package io.github.arethore.ha_auto_rtl433;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import io.github.arethore.ha_auto_rtl433.conf.ConfigFile;
import io.github.arethore.ha_auto_rtl433.logging.LoggingConfigurator;

public class App {
    public static void main(String[] args) throws Exception {
        if (args.length != 1) throw new IllegalArgumentException("Usage: java -jar ha-auto-rtl433.jar <config.yaml>");
        var file = new ConfigFile(Path.of(args[0]));
        LoggingConfigurator.configure(file.get().getLogback());
        var bridge = new Bridge(file);
        var admin = new AdminServer(bridge);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            admin.close();
            bridge.close();
        }));
        admin.start();
        bridge.start();
    }

    static ProcessBuilder buildProcess(String commandLine) {
        if (commandLine == null || commandLine.isBlank()) {
            throw new IllegalArgumentException("Command line must not be blank");
        }
        return new ProcessBuilder(parseCommand(commandLine));
    }

    static List<String> parseCommand(String commandLine) {
        List<String> args = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean inSingle = false;
        boolean inDouble = false;
        boolean escaped = false;
        for (int i = 0; i < commandLine.length(); i++) {
            char c = commandLine.charAt(i);
            if (escaped) {
                current.append(c);
                escaped = false;
                continue;
            }
            if (c == '\\') {
                escaped = true;
                continue;
            }
            if (c == '\'' && !inDouble) {
                inSingle = !inSingle;
                continue;
            }
            if (c == '\"' && !inSingle) {
                inDouble = !inDouble;
                continue;
            }
            if (!inSingle && !inDouble && Character.isWhitespace(c)) {
                if (current.length() > 0) {
                    args.add(current.toString());
                    current.setLength(0);
                }
                continue;
            }
            current.append(c);
        }
        if (escaped || inSingle || inDouble) {
            throw new IllegalArgumentException("Command line contains unfinished quotes or escapes");
        }
        if (current.length() > 0) {
            args.add(current.toString());
        }
        if (args.isEmpty()) {
            throw new IllegalArgumentException("Command line produced no arguments");
        }
        return args;
    }

}
