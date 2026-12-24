package io.github.alexandertyagunov.lobsterdb;

import java.io.IOException;
import java.net.InetAddress;
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** The one server of a client. */
record Address(boolean isTls, String host, int port) {
    // Everything else is refused: a user, a password, a path, a query, a fragment and an IPv6 zone.
    private static final Pattern FORM =
            Pattern.compile("(https?)://(\\[[0-9a-fA-F:.]{2,45}]|[A-Za-z0-9.-]{1,253})(?::([0-9]{1,5}))?/?");
    private static final Pattern LOOPBACK = Pattern.compile("127((?:\\.(?:0|[1-9][0-9]{0,2})){3})");
    private static final byte[] LOOPBACK_6 = {0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1};

    static Address parse(String text) {
        Matcher parts = FORM.matcher(text);
        if (!parts.matches()) {
            // The address can have a password, so the error does not show it.
            throw new LobsterException.Config(
                    "the address must be https://HOST[:PORT], without a user, a path or a query");
        }
        boolean isTls = parts.group(1).equals("https");
        String host = parts.group(2).replaceAll("[\\[\\]]", "");
        int port = parts.group(3) == null ? (isTls ? 443 : 80) : Integer.parseInt(parts.group(3));
        if (port == 0 || port > 0xFFFF) {
            throw new LobsterException.Config("the port is not valid");
        }
        if (!isTls && loopback(host).isEmpty()) {
            throw new LobsterException.Config("plain http is only for this computer. Use https");
        }
        // The header Host has the address too. With https, it keeps the name, as the certificate does.
        return new Address(isTls, !isTls && host.equalsIgnoreCase("localhost") ? "127.0.0.1" : host, port);
    }

    /** The host and the port, as the header Host needs it. */
    String authority() {
        return (host.contains(":") ? "[" + host + "]" : host) + ":" + port;
    }

    /**
     * The addresses to connect to. The name localhost is always 127.0.0.1, without a lookup, so a changed list
     * of names cannot send a token to another computer. Without TLS, no other name is permitted.
     */
    List<InetAddress> resolve() throws IOException {
        Optional<byte[]> known = loopback(host);
        if (known.isPresent() || !isTls) {
            return List.of(InetAddress.getByAddress(host, known.orElseThrow()));
        }
        return List.of(InetAddress.getAllByName(host));
    }

    /**
     * The bytes of a loopback address in its usual form, or nothing. A name with more, such as "localhost." or
     * "a.localhost", needs a lookup, so it is not one of them.
     */
    private static Optional<byte[]> loopback(String host) {
        if (host.equals("::1")) {
            return Optional.of(LOOPBACK_6);
        }
        if (host.equalsIgnoreCase("localhost")) {
            return Optional.of(new byte[] {127, 0, 0, 1});
        }
        Matcher rest = LOOPBACK.matcher(host);
        if (!rest.matches()) {
            return Optional.empty();
        }
        byte[] bytes = {127, 0, 0, 0};
        String[] parts = rest.group(1).substring(1).split("\\.");
        for (int i = 0; i < 3; i++) {
            int part = Integer.parseInt(parts[i]);
            if (part > 255) {
                return Optional.empty();
            }
            bytes[i + 1] = (byte) part;
        }
        return Optional.of(bytes);
    }

    @Override
    public String toString() {
        return "Address";
    }
}
