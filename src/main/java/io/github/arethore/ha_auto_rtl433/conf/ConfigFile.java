package io.github.arethore.ha_auto_rtl433.conf;

import java.io.IOException;
import java.io.StringReader;
import java.io.StringWriter;
import java.nio.file.*;
import java.util.*;
import java.util.function.Consumer;
import org.yaml.snakeyaml.*;
import org.yaml.snakeyaml.nodes.*;

/** Edit the YAML node tree so unaffected comments, scalar types and quoting survive. */
public final class ConfigFile {
    private final Path path;
    private String document;
    private volatile Config current;

    public ConfigFile(Path path) throws IOException {
        this.path = path.toRealPath();
        document = Files.readString(this.path);
        current = parse(document);
    }

    public Config get() { return current; }
    public Path statePath() { return path.resolveSibling(path.getFileName() + ".state.json"); }

    private static Config parse(String source) {
        try {
            Config config = ConfigManager.parse(source);
            return config == null ? new Config() : config;
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("Invalid YAML configuration", e);
        }
    }

    public synchronized void update(Consumer<Editor> edit) throws IOException {
        if (!Files.readString(path).equals(document))
            throw new ConcurrentModificationException("The YAML file changed on disk. Restart the application to load it.");
        LoaderOptions loader = new LoaderOptions();
        loader.setProcessComments(true);
        DumperOptions dumper = new DumperOptions();
        dumper.setProcessComments(true);
        dumper.setDefaultFlowStyle(DumperOptions.FlowStyle.BLOCK);
        Yaml yaml = new Yaml(loader, dumper);
        Node root = yaml.compose(new StringReader(document));
        Editor editor = new Editor(yaml, root instanceof MappingNode map ? map : (MappingNode) yaml.represent(Map.of()));
        edit.accept(editor);
        StringWriter writer = new StringWriter();
        yaml.serialize(editor.root, writer);
        String next = writer.toString();
        Config candidate = parse(next);
        atomicWrite(path, next);
        document = next;
        current = candidate;
    }

    public static void atomicWrite(Path path, String content) throws IOException {
        Path tmp = Files.createTempFile(path.toAbsolutePath().getParent(), ".rtl433-", ".tmp");
        try {
            Files.writeString(tmp, content);
            if (Files.exists(path) && Files.getFileStore(tmp).supportsFileAttributeView("posix"))
                Files.setPosixFilePermissions(tmp, Files.getPosixFilePermissions(path));
            Files.move(tmp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    public static final class Editor {
        /** A user-defined map key, distinct from a bean property with YAML spelling aliases. */
        public record MapKey(String name) {}
        private final Yaml yaml;
        private final MappingNode root;
        Editor(Yaml yaml, MappingNode root) { this.yaml = yaml; this.root = root; }

        public void set(Object value, Object... path) {
            Node parent = root;
            for (int i = 0; i < path.length; i++) {
                boolean last = i == path.length - 1;
                Object replacement = last ? value : path[i+1] instanceof Integer ? List.of() : Map.of();
                if (parent instanceof SequenceNode list && path[i] instanceof Integer index) {
                    if (index == list.getValue().size()) list.getValue().add(yaml.represent(replacement));
                    else if (last) list.getValue().set(index, yaml.represent(value));
                    parent = list.getValue().get(index);
                } else {
                    MappingNode map = (MappingNode) parent;
                    boolean literal = path[i] instanceof MapKey;
                    String key = literal ? ((MapKey) path[i]).name() : (String) path[i];
                    List<NodeTuple> fields = map.getValue();
                    int index = 0;
                    while (index < fields.size()) {
                        String field = ((ScalarNode) fields.get(index).getKeyNode()).getValue();
                        if (field.equals(key) || (!literal && (field.replace("_", "").equalsIgnoreCase(key.replace("_", "")) ||
                                (key.equals("class") && field.equals("entityClass"))))) break;
                        index++;
                    }
                    if (index == fields.size()) {
                        fields.add(new NodeTuple(yaml.represent(key), yaml.represent(replacement)));
                    } else if (last || fields.get(index).getValueNode().getTag().equals(Tag.NULL)) {
                        NodeTuple old = fields.get(index);
                        Node node = yaml.represent(replacement);
                        node.setBlockComments(old.getValueNode().getBlockComments());
                        node.setInLineComments(old.getValueNode().getInLineComments());
                        node.setEndComments(old.getValueNode().getEndComments());
                        fields.set(index, new NodeTuple(old.getKeyNode(), node));
                    }
                    parent = fields.get(index).getValueNode();
                }
            }
        }
    }
}
