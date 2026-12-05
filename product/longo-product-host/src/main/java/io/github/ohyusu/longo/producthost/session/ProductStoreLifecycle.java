package io.github.ohyusu.longo.producthost.session;

import io.github.ohyusu.longo.producthost.statefile.OwnerPrivateStateFiles;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.*;

/** Fixed Product store bootstrap. No business owner constructor or external resource is invoked here. */
final class ProductStoreLifecycle {
    private static final int LIMIT = 128 * 1024;
    private static final tools.jackson.databind.json.JsonMapper BOOTSTRAP_JSON =
            io.github.ohyusu.longo.producthost.statefile.RetainedStateJson.mapper().rebuild()
                    .disable(tools.jackson.databind.SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS).build();
    private static final List<String> COMPONENTS = List.of("catalog", "ui", "briefs", "artifacts", "inbox",
            "evidence", "recovery", "resources", "durable");
    private static final List<String> CATALOG_DIRS = List.of("sessions", "staging", "locks", "retirement-claims",
            "retired-identities", "deletions");
    // Bootstrap grants resource preparation, not execution or Session ownership.
    private static final List<String> CAPABILITIES = List.of("resourcePreparation");
    private static final String INITIAL = "store.initializing.tmp";
    private static final String ACTIVATING = "store.activating.tmp";
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSS'Z'")
            .withZone(java.time.ZoneOffset.UTC);

    record Active(Path directory, UUID storeId, UUID bootstrapOperationId, String createdAt) {
        byte[] descriptor(boolean active) { return ProductStoreLifecycle.descriptor(this, active); }
    }

    static Active initializeFresh(Path requested) throws IOException {
        Path root = canonical(requested, true);
        if (!exists(root.resolve("store.lock"))) {
            try { requireNames(root, Set.of(INITIAL, "store.lock")); }
            catch (IllegalArgumentException foreign) {
                if (!exists(root.resolve("store.lock"))) throw foreign;
            }
        }
        return OwnerPrivateStateFiles.withLock(root.resolve("store.lock"), "Product store lock", () -> {
            try {
                Set<String> top = new HashSet<>(COMPONENTS);
                top.remove("catalog"); top.add("catalog-v10");
                top.addAll(Set.of("store.lock", "store.json", INITIAL, ACTIVATING));
                requireNames(root, top);
                Path descriptor = root.resolve("store.json");
                Active value;
                if (!exists(descriptor)) {
                    requireNames(root, Set.of("store.lock", INITIAL));
                    Path temp = root.resolve(INITIAL);
                    if (exists(temp)) {
                        byte[] original = read(temp, LIMIT);
                        try { value = decode(original, root, false); }
                        catch (RuntimeException invalid) {
                            if (!initialPrefix(original, root)) throw invalid;
                            Files.delete(temp); forceDirectory(root);
                            value = fresh(root);
                        }
                    } else value = fresh(root);
                    publish(descriptor, temp, value.descriptor(false), false);
                } else {
                    byte[] original = read(descriptor, LIMIT);
                    boolean active = isActive(original);
                    value = decode(original, root, active);
                    if (active) {
                        requireAbsent(root.resolve(INITIAL));
                        validateLayout(value, false);
                        confirm(value);
                        removeExpectedPrefix(root.resolve(ACTIVATING), value.descriptor(true));
                        return value;
                    }
                    // A redundant initial temporary must preserve the exact original identity.
                    if (exists(root.resolve(INITIAL))) {
                        requireExact(root.resolve(INITIAL), original);
                        forceFile(descriptor); forceDirectory(root);
                        Files.delete(root.resolve(INITIAL)); forceDirectory(root);
                    }
                }
                // Validate all observed prefixes before extending any component.
                validateLayout(value, true);
                for (String component : COMPONENTS) {
                    Path dir = componentPath(root, component);
                    makeDirectory(dir);
                    publish(dir.resolve("component.json"), dir.resolve("component.json.initializing.tmp"),
                            component(value, component), false);
                }
                Path catalog = root.resolve("catalog-v10");
                for (String name : CATALOG_DIRS) makeDirectory(catalog.resolve(name));
                makeDirectory(catalog.resolve("staging/deletions"));
                publish(catalog.resolve("manifest.json"), catalog.resolve("manifest.json.initializing.tmp"),
                        manifest(value), false);
                validateLayout(value, false);
                publish(descriptor, root.resolve(ACTIVATING), value.descriptor(true), true);
                confirm(value);
                return value;
            } catch (IOException uncertain) {
                OwnerPrivateStateFiles.retainUncertainOperation(root.resolve("store.lock"), uncertain);
                throw uncertain;
            }
        });
    }

    static Active openExisting(Path requested) throws IOException {
        Path root = canonical(requested, false);
        Path lock = root.resolve("store.lock");
        if (!exists(lock) || !exists(root.resolve("store.json"))) throw new IllegalStateException("store.not-initialized");
        return OwnerPrivateStateFiles.withExistingLock(lock, "Product store lock", () -> {
            try {
                byte[] bytes = read(root.resolve("store.json"), LIMIT);
                if (!isActive(bytes)) {
                    decode(bytes, root, false);
                    throw new IllegalStateException("store.initialization-pending: explicit resume required");
                }
                Active value = decode(bytes, root, true);
                requireAbsent(root.resolve(INITIAL)); requireAbsent(root.resolve(ACTIVATING));
                validateLayout(value, false);
                confirm(value);
                return value;
            } catch (IOException uncertain) {
                OwnerPrivateStateFiles.retainUncertainOperation(lock, uncertain);
                throw uncertain;
            }
        });
    }

    static void revalidate(Active expected) throws IOException {
        requireExact(expected.directory.resolve("store.json"), expected.descriptor(true));
        requireAbsent(expected.directory.resolve(INITIAL)); requireAbsent(expected.directory.resolve(ACTIVATING));
        validateLayout(expected, false);
    }

    private static Active fresh(Path root) {
        return new Active(root, UUID.randomUUID(), UUID.randomUUID(), TIME.format(Instant.now()));
    }
    private static byte[] descriptor(Active value, boolean active) {
        var fields = new LinkedHashMap<String,Object>();
        fields.put("formatVersion", 1); fields.put("layoutVersion", 1); fields.put("storeId", value.storeId.toString());
        fields.put("canonicalDataDirectory", value.directory.toString());
        fields.put("bootstrapOperationId", value.bootstrapOperationId.toString());
        fields.put("state", active ? "ACTIVE" : "INITIALIZING");
        fields.put("enabledCapabilities", CAPABILITIES); fields.put("createdAt", value.createdAt);
        return canonicalBytes(fields);
    }
    private static byte[] component(Active v, String name) {
        var fields = new LinkedHashMap<String,Object>();
        fields.put("formatVersion", 1); fields.put("storeId", v.storeId.toString());
        fields.put("bootstrapOperationId", v.bootstrapOperationId.toString()); fields.put("component", name);
        fields.put("layoutVersion", 1); fields.put("ownerSchema", name.equals("catalog") ? 10 : 1);
        return canonicalBytes(fields);
    }
    private static byte[] manifest(Active v) {
        var fields = new LinkedHashMap<String,Object>();
        fields.put("formatVersion", 10); fields.put("storeId", v.storeId.toString());
        fields.put("bootstrapOperationId", v.bootstrapOperationId.toString()); fields.put("layoutVersion", 1);
        return canonicalBytes(fields);
    }
    private static byte[] canonicalBytes(Object fields) {
        byte[] json = BOOTSTRAP_JSON.writeValueAsBytes(fields);
        if (json.length >= LIMIT) throw invalid();
        byte[] result = Arrays.copyOf(json, json.length + 1); result[json.length] = '\n'; return result;
    }
    private static Active decode(byte[] bytes, Path root, boolean active) {
        var n = WorkspaceResourceDocuments.read(bytes, LIMIT);
        UUID store = uuid(WorkspaceResourceDocuments.string(n, "storeId"));
        UUID operation = uuid(WorkspaceResourceDocuments.string(n, "bootstrapOperationId"));
        String timestamp = WorkspaceResourceDocuments.string(n, "createdAt");
        if (!timestamp.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}\\.[0-9]{3}Z")
                || timestamp.startsWith("0000") || !TIME.format(Instant.parse(timestamp)).equals(timestamp)) throw invalid();
        Active value = new Active(root, store, operation, timestamp);
        if (!Arrays.equals(bytes, value.descriptor(active))) throw invalid();
        return value;
    }
    private static UUID uuid(String value) {
        UUID parsed = UUID.fromString(value);
        if (parsed.version() != 4 || parsed.variant() != 2 || !parsed.toString().equals(value)) throw invalid();
        return parsed;
    }
    private static boolean isActive(byte[] bytes) {
        return "ACTIVE".equals(WorkspaceResourceDocuments.string(WorkspaceResourceDocuments.read(bytes, LIMIT), "state"));
    }

    private static void validateLayout(Active v, boolean initializing) throws IOException {
        Set<String> top = new HashSet<>(COMPONENTS); top.remove("catalog"); top.add("catalog-v10");
        top.addAll(Set.of("store.lock", "store.json", INITIAL, ACTIVATING)); requireNames(v.directory, top);
        for (String name : COMPONENTS) {
            Path directory = componentPath(v.directory, name);
            if (!exists(directory)) { if (initializing) continue; throw invalid(); }
            existingDirectory(directory);
            if (initializing) {
                Set<String> names = new HashSet<>(Set.of("component.json", "component.json.initializing.tmp"));
                if (name.equals("catalog")) { names.addAll(CATALOG_DIRS); names.addAll(Set.of("manifest.json", "manifest.json.initializing.tmp")); }
                requireNames(directory, names);
            }
            validateRecord(directory.resolve("component.json"), component(v, name), initializing);
        }
        Path catalog = v.directory.resolve("catalog-v10");
        if (!exists(catalog)) return;
        for (String name : CATALOG_DIRS) {
            Path child = catalog.resolve(name);
            if (!exists(child)) { if (initializing) continue; throw invalid(); }
            existingDirectory(child);
            if (initializing) requireNames(child, name.equals("staging") ? Set.of("deletions") : Set.of());
        }
        Path deletionStage = catalog.resolve("staging/deletions");
        if (exists(deletionStage)) { existingDirectory(deletionStage); if (initializing) requireNames(deletionStage, Set.of()); }
        else if (!initializing) throw invalid();
        validateRecord(catalog.resolve("manifest.json"), manifest(v), initializing);
    }
    private static void validateRecord(Path target, byte[] expected, boolean initializing) throws IOException {
        Path temp = target.resolveSibling(target.getFileName() + ".initializing.tmp");
        if (exists(target)) requireExact(target, expected); else if (!initializing) throw invalid();
        if (exists(temp)) {
            if (!initializing) throw new IllegalStateException("store.initialization-pending: explicit resume required");
            byte[] bytes = read(temp, expected.length);
            if (!prefix(bytes, expected)) throw invalid();
        }
    }
    private static void confirm(Active v) throws IOException {
        forceFile(v.directory.resolve("store.json"));
        for (String name : COMPONENTS) {
            Path directory = componentPath(v.directory, name);
            forceFile(directory.resolve("component.json")); forceDirectory(directory);
        }
        Path catalog = v.directory.resolve("catalog-v10");
        forceFile(catalog.resolve("manifest.json"));
        forceDirectory(catalog.resolve("staging/deletions"));
        for (String name : CATALOG_DIRS) forceDirectory(catalog.resolve(name));
        forceDirectory(catalog); forceDirectory(v.directory);
    }
    private static void publish(Path target, Path temp, byte[] expected, boolean replace) throws IOException {
        if (exists(target) && !replace) {
            requireExact(target, expected); forceFile(target); forceDirectory(target.getParent());
            removeExpectedPrefix(temp, expected); return;
        }
        if (exists(temp)) {
            byte[] bytes = read(temp, expected.length);
            if (!prefix(bytes, expected)) throw invalid();
            if (bytes.length < expected.length) { Files.delete(temp); forceDirectory(temp.getParent()); }
        }
        if (!exists(temp)) {
            try (FileChannel out = FileChannel.open(temp, Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE,
                    LinkOption.NOFOLLOW_LINKS), privateAttributes(temp.getParent(), false))) {
                ByteBuffer buffer = ByteBuffer.wrap(expected); while (buffer.hasRemaining()) out.write(buffer); out.force(true);
            }
        } else forceFile(temp);
        forceDirectory(temp.getParent());
        if (replace) Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        else Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE);
        forceFile(target); forceDirectory(target.getParent());
    }
    private static void removeExpectedPrefix(Path temp, byte[] expected) throws IOException {
        if (!exists(temp)) return;
        if (!prefix(read(temp, expected.length), expected)) throw invalid();
        Files.delete(temp); forceDirectory(temp.getParent());
    }
    private static boolean prefix(byte[] actual, byte[] expected) {
        return actual.length <= expected.length && Arrays.equals(actual, Arrays.copyOf(expected, actual.length));
    }

    /** Exact finite template scanner; UUID and Gregorian timestamp are the only free slots. */
    static boolean initialPrefix(byte[] bytes, Path root) {
        if (bytes.length >= LIMIT) return false;
        String first = "00000000-0000-4000-8000-000000000000";
        String second = "11111111-1111-4111-8111-111111111111";
        byte[] template = new Active(root, UUID.fromString(first), UUID.fromString(second), "2026-01-01T00:00:00.000Z").descriptor(false);
        if (bytes.length >= template.length) return false;
        int firstAt = indexOf(template, first.getBytes(StandardCharsets.US_ASCII));
        int secondAt = indexOf(template, "\"bootstrapOperationId\":\"".getBytes(StandardCharsets.US_ASCII)) + 24;
        int timeAt = indexOf(template, "\"createdAt\":\"".getBytes(StandardCharsets.US_ASCII)) + 13;
        for (int i = 0; i < bytes.length; i++) {
            int slot = i >= firstAt && i < firstAt + 36 ? i-firstAt : i >= secondAt && i < secondAt+36 ? i-secondAt : -1;
            if (slot >= 0) {
                char c = (char) bytes[i];
                if (slot == 8 || slot == 13 || slot == 18 || slot == 23) { if (c != '-') return false; }
                else if (slot == 14) { if (c != '4') return false; }
                else if (slot == 19) { if ("89ab".indexOf(c) < 0) return false; }
                else if ("0123456789abcdef".indexOf(c) < 0) return false;
            } else if (i < timeAt || i >= timeAt + 24) { if (bytes[i] != template[i]) return false; }
        }
        if (bytes.length <= timeAt) return true;
        return timestampPrefix(new String(bytes, timeAt, Math.min(bytes.length-timeAt, 24), StandardCharsets.US_ASCII));
    }
    private static boolean timestampPrefix(String value) {
        String format = "0000-00-00T00:00:00.000Z";
        for (int i=0; i<value.length(); i++) {
            char marker = format.charAt(i), c=value.charAt(i);
            if (marker=='0' ? c<'0'||c>'9' : c!=marker) return false;
        }
        int[][] ranges={{0,4,1,9999},{5,2,1,12},{8,2,1,31},{11,2,0,23},{14,2,0,59},{17,2,0,59},{20,3,0,999}};
        for (int[] range:ranges) {
            if (value.length() <= range[0]) break;
            String part=value.substring(range[0],Math.min(value.length(),range[0]+range[1]));
            int low=Integer.parseInt(part)*(int)Math.pow(10,range[1]-part.length());
            int high=low+(int)Math.pow(10,range[1]-part.length())-1;
            int max=range[3];
            if (range[0]==8) max=LocalDate.of(Integer.parseInt(value.substring(0,4)),Integer.parseInt(value.substring(5,7)),1).lengthOfMonth();
            if (low>max || high<range[2]) return false;
        }
        return true;
    }
    private static int indexOf(byte[] bytes, byte[] token) {
        outer: for(int i=0;i<=bytes.length-token.length;i++){for(int j=0;j<token.length;j++)if(bytes[i+j]!=token[j])continue outer;return i;}
        throw new IllegalStateException();
    }
    private static Path canonical(Path requested, boolean create) throws IOException {
        Path root = Objects.requireNonNull(requested).toAbsolutePath().normalize();
        if (!exists(root)) {
            if (!create) throw new IllegalStateException("store.not-initialized");
            Path parent=root.getParent();
            if (parent==null || !Files.isDirectory(parent,LinkOption.NOFOLLOW_LINKS) || !parent.toRealPath().equals(parent)) throw invalid();
            makeDirectory(root); forceDirectory(parent);
        }
        existingDirectory(root); return root;
    }
    private static void makeDirectory(Path directory) throws IOException {
        if (!exists(directory)) {
            try { Files.createDirectory(directory,privateAttributes(directory.getParent(),true)); }
            catch (FileAlreadyExistsException concurrent) { existingDirectory(directory); }
        }
        existingDirectory(directory); forceDirectory(directory); forceDirectory(directory.getParent());
    }
    private static void existingDirectory(Path directory) throws IOException {
        if (!Files.isDirectory(directory,LinkOption.NOFOLLOW_LINKS) || !directory.toRealPath().equals(directory)) throw invalid();
        OwnerPrivateStateFiles.requirePrivate(directory,"Product store directory");
    }
    private static void requireNames(Path directory,Set<String> allowed) throws IOException {
        try(var paths=Files.newDirectoryStream(directory)){for(Path child:paths)if(!allowed.contains(child.getFileName().toString()))throw invalid();}
    }
    static byte[] read(Path path,int limit) throws IOException {
        OwnerPrivateStateFiles.requirePrivateRegularFile(path,"Product store control record");
        try(var in=Files.newInputStream(path,StandardOpenOption.READ,LinkOption.NOFOLLOW_LINKS)){
            byte[] bytes=in.readNBytes(limit+1);if(bytes.length>limit)throw invalid();return bytes;
        }
    }
    private static void requireExact(Path path,byte[] expected)throws IOException{if(!Arrays.equals(read(path,expected.length),expected))throw invalid();}
    private static void requireAbsent(Path path){if(exists(path))throw new IllegalStateException("store.initialization-pending: explicit resume required");}
    private static Path componentPath(Path root,String component){return root.resolve(component.equals("catalog")?"catalog-v10":component);}
    private static boolean exists(Path path){return Files.exists(path,LinkOption.NOFOLLOW_LINKS);}
    static FileAttribute<?>[] privateAttributes(Path parent,boolean directory)throws IOException{
        if(!Files.getFileStore(parent).supportsFileAttributeView("posix"))throw new IOException("store.filesystem-unqualified: POSIX private creation required");
        return new FileAttribute<?>[]{PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString(directory?"rwx------":"rw-------"))};
    }
    private static void forceFile(Path path)throws IOException{try(var channel=FileChannel.open(path,StandardOpenOption.WRITE,LinkOption.NOFOLLOW_LINKS)){channel.force(true);}}
    private static void forceDirectory(Path path)throws IOException{OwnerPrivateStateFiles.forceDirectory(path);}
    private static IllegalArgumentException invalid(){return new IllegalArgumentException("store.layout-invalid: original Product bootstrap conflicts");}
}
