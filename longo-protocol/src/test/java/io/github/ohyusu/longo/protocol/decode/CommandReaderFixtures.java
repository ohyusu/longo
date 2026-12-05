package io.github.ohyusu.longo.protocol.decode;

import io.github.ohyusu.longo.api.wire.CommandIntentInput;
import io.github.ohyusu.longo.api.session.InteractionRef;
import io.github.ohyusu.longo.api.session.SessionRef;
import io.github.ohyusu.longo.api.session.TurnRef;
import io.github.ohyusu.longo.protocol.json.RawJsonDocument;
import io.github.ohyusu.longo.protocol.json.StrictJsonReader;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.Properties;

/**
 * Fixed independent inputs; this helper never generates expected canonical JSON.
 */
final class CommandReaderFixtures {
    static final String VERSION = "cfa.command-intent/1";
    static final int CAP = 1_048_576;
    static final Properties REQUESTS = load("requests.properties");
    static final Properties GOLDEN = load("golden.properties");
    static final Properties BOUNDARY = load("boundary.properties");
    static final Properties REJECTIONS = load("rejections.properties");

    private CommandReaderFixtures() {
    }

    static Properties load(String name) {
        Properties result = new Properties();
        try (InputStream source = CommandReaderFixtures.class.getResourceAsStream("/command-reader/" + name)) {
            if (source == null) {
                throw new AssertionError("Missing fixed oracle: " + name);
            }
            result.load(source);
            return result;
        } catch (Exception failure) {
            throw new AssertionError("Unable to load fixed oracle", failure);
        }
    }

    static List<String> ids(Properties source) {
        return List.of(source.getProperty("ids").split(","));
    }

    static byte[] bytes(Properties source, String key) {
        return Base64.getDecoder().decode(source.getProperty(key));
    }

    static String text(Properties source, String key) {
        return new String(bytes(source, key), StandardCharsets.UTF_8);
    }

    static byte[] utf8(String input) {
        return input.getBytes(StandardCharsets.UTF_8);
    }

    static RawJsonDocument raw(byte[] input) {
        return StrictJsonReader.read(input, StrictJsonReader.MAX_SUPPORTED_BYTES);
    }

    static SelectedCommandReader.DecodedCommand read(String input, CommandReadContext context) {
        return SelectedCommandReader.forVersion(VERSION).read(raw(utf8(input)), context);
    }

    static SelectedCommandReader.DecodedCommand golden(String id) {
        return SelectedCommandReader.forVersion(VERSION).read(raw(bytes(REQUESTS, id + ".body")), context(id));
    }

    static CommandReadContext context(String id) {
        String prefix = id + ".";
        var actor = new CommandIntentInput.IntentActor(text(REQUESTS, prefix + "actor.issuerId"),
                text(REQUESTS, prefix + "actor.subjectId"),
                CommandIntentInput.ActorKind.valueOf(text(REQUESTS, prefix + "actor.kind")));
        Optional<CommandIntentInput.IntentDelegation> delegation = REQUESTS.containsKey(prefix + "delegation.issuerId")
                ? Optional.of(
                        new CommandIntentInput.IntentDelegation(text(REQUESTS, prefix + "delegation.issuerId"),
                                text(REQUESTS, prefix + "delegation.grantId"),
                                Long.parseLong(text(REQUESTS, prefix + "delegation.grantRevision")),
                                text(REQUESTS, prefix + "delegation.grantMaterialRef")))
                : Optional.empty();
        String scope = text(REQUESTS, prefix + "scope");
        String kind = REQUESTS.getProperty(prefix + "kind");
        if (kind.equals("CREATE_SESSION")) {
            return new CommandReadContext.Create(scope, actor, delegation);
        }
        SessionRef session = SessionRef.of(scope, text(REQUESTS, prefix + "sessionId"));
        return switch (kind) {
            case "SUBMIT" -> new CommandReadContext.Submit(session, actor, delegation);
            case "CLOSE_NEW_WORK" -> new CommandReadContext.CloseNewWork(session, actor, delegation);
            case "SEAL_COMMANDS" -> new CommandReadContext.SealCommands(session, actor, delegation);
            case "CANCEL_TURN" -> new CommandReadContext.Cancel(TurnRef.of(session, text(REQUESTS, prefix + "turnId")),
                    actor, delegation);
            case "RESPOND" -> new CommandReadContext.Respond(InteractionRef.of(TurnRef.of(session,
                                    text(REQUESTS, prefix + "turnId")), text(REQUESTS, prefix + "interactionId")), actor,
                    delegation);
            default -> throw new AssertionError("Unknown independent context kind");
        };
    }

    static CommandReadContext baseContext(String kind) {
        return context(
                switch (kind) {
                    case "CREATE_SESSION" -> "create-minimal";
                    case "SUBMIT" -> "submit-minimal";
                    case "CANCEL_TURN" -> "cancel-minimal";
                    case "RESPOND" -> "respond-approve";
                    case "CLOSE_NEW_WORK" -> "close-minimal";
                    case "SEAL_COMMANDS" -> "seal-minimal";
                    default -> throw new AssertionError("Unknown independent context kind");
                });
    }

    static String quote(String value) {
        StringBuilder result = new StringBuilder().append((char) 34);
        for (int i = 0; i < value.length(); i++) {
            char unit = value.charAt(i);
            if (unit == 34 || unit == 92) {
                result.append((char) 92).append(unit);
            } else if (unit < 32) {
                result.append((char) 92).append('u');
                String hex = Integer.toHexString(unit);
                result.append("0".repeat(4 - hex.length())).append(hex);
            } else {
                result.append(unit);
            }
        }
        return result.append((char) 34).toString();
    }

    static String textBody(String text) {
        return "{\"input\":{\"content\":[{\"type\":\"text\",\"text\":" + quote(text) + "}]}}";
    }

    static String resourceBody(String descriptor) {
        return "{\"input\":{\"content\":[{\"type\":\"resource\",\"descriptor\":" + descriptor + "}]}}";
    }

    static String providerBody(String name, String provider, String resource) {
        return resourceBody(
                "{\"type\":\"providerOwned\",\"mediaType\":\"image/png\",\"name\":" + quote(name) + ",\"providerId\":"
                + quote(provider) + ",\"resourceId\":" + quote(resource) + "}");
    }

    static String emoji(int count) {
        return new String(Character.toChars(0x1F600)).repeat(count);
    }

    static String sha256(byte[] bytes) {
        try {
            return "sha256:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (Exception impossible) {
            throw new AssertionError(impossible);
        }
    }

    static byte[] join(byte[]... parts) {
        int length = 0;
        for (byte[] part : parts) {
            length = Math.addExact(length, part.length);
        }
        byte[] result = new byte[length];
        int at = 0;
        for (byte[] part : parts) {
            System.arraycopy(part, 0, result, at, part.length);
            at += part.length;
        }
        return result;
    }
}
