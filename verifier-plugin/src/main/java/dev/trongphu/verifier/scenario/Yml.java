package dev.trongphu.verifier.scenario;

import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.error.MarkedYAMLException;
import org.yaml.snakeyaml.nodes.MappingNode;
import org.yaml.snakeyaml.nodes.Node;
import org.yaml.snakeyaml.nodes.ScalarNode;
import org.yaml.snakeyaml.nodes.SequenceNode;
import org.yaml.snakeyaml.nodes.Tag;

import java.io.StringReader;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** YAML access that keeps line numbers, so every error can point at the offending line. */
public final class Yml {
    public static final class Error extends RuntimeException {
        public Error(int line, String message) { super("dòng " + line + ": " + message); }
    }

    private final Node node;

    private Yml(Node node) { this.node = node; }

    public static Yml parse(String text) {
        try {
            Node root = new Yaml(new SafeConstructor(new LoaderOptions())).compose(new StringReader(text));
            if (root == null) throw new Error(1, "file trống");
            return new Yml(root);
        } catch (MarkedYAMLException e) {
            throw new Error(e.getProblemMark() == null ? 1 : e.getProblemMark().getLine() + 1, e.getProblem());
        }
    }

    public int line() { return node.getStartMark().getLine() + 1; }

    public Error error(String message) { return new Error(line(), message); }

    public boolean isMap() { return node instanceof MappingNode; }

    public Map<String, Yml> map() {
        if (!(node instanceof MappingNode mapping)) throw error("cần một nhóm khoá: giá trị");
        Map<String, Yml> out = new LinkedHashMap<>();
        for (var tuple : mapping.getValue()) {
            Yml key = new Yml(tuple.getKeyNode());
            if (out.put(key.string(), new Yml(tuple.getValueNode())) != null) throw key.error("khoá bị lặp");
        }
        return out;
    }

    public List<Yml> list() {
        if (!(node instanceof SequenceNode sequence)) throw error("cần một danh sách");
        List<Yml> out = new ArrayList<>();
        sequence.getValue().forEach(n -> out.add(new Yml(n)));
        return out;
    }

    public String string() {
        if (node instanceof ScalarNode scalar && !scalar.getTag().equals(Tag.NULL)) return scalar.getValue();
        throw error("cần một giá trị đơn");
    }

    public int integer(int min, int max) {
        try {
            int value = Integer.parseInt(string());
            if (value >= min && value <= max) return value;
        } catch (NumberFormatException ignored) {
            // reported below
        }
        throw error("cần số nguyên trong khoảng " + min + ".." + max);
    }

    public boolean bool() {
        String s = string();
        if (s.equals("true")) return true;
        if (s.equals("false")) return false;
        throw error("cần true hoặc false");
    }
}
