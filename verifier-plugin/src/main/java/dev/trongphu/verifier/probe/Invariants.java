package dev.trongphu.verifier.probe;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/** Compares the economy before and after a concurrent burst. Pure. */
public final class Invariants {
    /** balances is empty without an economy provider; items are totals per material over all bots. */
    public record State(Map<String, Double> balances, Map<String, Integer> items) {}

    public record Result(String invariant, String status, String detail) {}

    private Invariants() {}

    public static double total(State s) { return s.balances().values().stream().mapToDouble(Double::doubleValue).sum(); }

    /**
     * conserve-money: transfers between bots must not create or destroy money.
     * no-money-gain: the total must not grow. no-negative: no balance below zero.
     * no-item-gain: no material may become more numerous. conserve-items: totals must be equal.
     */
    public static List<Result> check(State before, State after, List<String> invariants) {
        List<Result> out = new ArrayList<>();
        for (String name : invariants) {
            boolean money = name.contains("money") || name.equals("no-negative");
            if (money && (before.balances().isEmpty() || after.balances().isEmpty())) {
                out.add(new Result(name, "INSUFFICIENT", "Không đọc được số dư (cần Vault)"));
                continue;
            }
            double delta = total(after) - total(before);
            Result r = switch (name) {
                case "conserve-money" -> verdict(name, Math.abs(delta) < 0.005, "chênh tổng số dư " + num(delta));
                case "no-money-gain" -> verdict(name, delta < 0.005, "chênh tổng số dư " + num(delta));
                case "no-negative" -> verdict(name, after.balances().values().stream().allMatch(v -> v >= 0),
                        "số dư thấp nhất " + num(after.balances().values().stream().mapToDouble(v -> v).min().orElse(0)));
                case "no-item-gain", "conserve-items" -> items(name, before, after);
                default -> new Result(name, "INSUFFICIENT", "Bất biến không tồn tại");
            };
            out.add(r);
        }
        return out;
    }

    private static Result items(String name, State before, State after) {
        Map<String, Integer> delta = new TreeMap<>(after.items());
        before.items().forEach((k, v) -> delta.merge(k, -v, Integer::sum));
        delta.values().removeIf(v -> v == 0 || (name.equals("no-item-gain") && v < 0));
        return verdict(name, delta.isEmpty(), delta.isEmpty() ? "không đổi" : "chênh " + delta);
    }

    private static Result verdict(String name, boolean ok, String detail) {
        return new Result(name, ok ? "PASS" : "FAIL", detail);
    }

    private static String num(double d) { return String.format(Locale.ROOT, "%.2f", d); }
}
