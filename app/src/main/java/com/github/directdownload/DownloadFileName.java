package com.github.directdownload;

import java.io.UnsupportedEncodingException;
import java.net.URLDecoder;
import java.util.ArrayList;
import java.util.List;

/** Helpers for extracting a safe destination name from a Content-Disposition value. */
final class DownloadFileName {

    private DownloadFileName() {
    }

    static String fromContentDisposition(String header) {
        if (header == null || header.isEmpty()) {
            return null;
        }

        String regularName = null;
        for (String parameter : splitParameters(header)) {
            int separator = parameter.indexOf('=');
            if (separator <= 0) {
                continue;
            }

            String key = parameter.substring(0, separator).trim();
            String value = unquote(parameter.substring(separator + 1).trim());
            if ("filename*".equalsIgnoreCase(key)) {
                String decoded = decodeExtendedValue(value);
                String safe = safeName(decoded);
                if (safe != null) {
                    return safe;
                }
            } else if ("filename".equalsIgnoreCase(key) && regularName == null) {
                regularName = safeName(value);
            }
        }
        return regularName;
    }

    static String safeName(String value) {
        if (value == null) {
            return null;
        }
        String name = value.trim();
        if (name.isEmpty() || ".".equals(name) || "..".equals(name)
                || name.indexOf('/') >= 0 || name.indexOf('\\') >= 0) {
            return null;
        }
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c < 0x20 || c == 0x7f) {
                return null;
            }
        }
        return name;
    }

    private static List<String> splitParameters(String header) {
        List<String> parameters = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean quoted = false;
        boolean escaped = false;
        for (int i = 0; i < header.length(); i++) {
            char c = header.charAt(i);
            if (escaped) {
                current.append(c);
                escaped = false;
                continue;
            }
            if (quoted && c == '\\') {
                current.append(c);
                escaped = true;
                continue;
            }
            if (c == '"') {
                quoted = !quoted;
                current.append(c);
            } else if (c == ';' && !quoted) {
                parameters.add(current.toString());
                current.setLength(0);
            } else {
                current.append(c);
            }
        }
        parameters.add(current.toString());
        return parameters;
    }

    private static String unquote(String value) {
        if (value.length() < 2 || value.charAt(0) != '"'
                || value.charAt(value.length() - 1) != '"') {
            return value;
        }
        StringBuilder result = new StringBuilder(value.length() - 2);
        for (int i = 1; i < value.length() - 1; i++) {
            char c = value.charAt(i);
            if (c == '\\' && i + 1 < value.length() - 1) {
                c = value.charAt(++i);
            }
            result.append(c);
        }
        return result.toString();
    }

    private static String decodeExtendedValue(String value) {
        int charsetEnd = value.indexOf('\'');
        int languageEnd = charsetEnd < 0 ? -1 : value.indexOf('\'', charsetEnd + 1);
        if (charsetEnd <= 0 || languageEnd < 0) {
            return null;
        }
        String charset = value.substring(0, charsetEnd);
        String encoded = value.substring(languageEnd + 1).replace("+", "%2B");
        try {
            return URLDecoder.decode(encoded, charset);
        } catch (IllegalArgumentException | UnsupportedEncodingException ignored) {
            return null;
        }
    }
}
