package dev.trongphu.verifier;

import io.papermc.paper.ServerBuildInfo;
import net.kyori.adventure.key.Key;

import java.time.Instant;
import java.util.Optional;
import java.util.OptionalInt;

/** Loaded through ServiceLoader so that Bukkit.setServer works in tests. */
public final class FakeBuildInfo implements ServerBuildInfo {
    @Override public Key brandId() { return ServerBuildInfo.BRAND_PAPER_ID; }
    @Override public boolean isBrandCompatible(Key id) { return id.equals(brandId()); }
    @Override public String brandName() { return "fake"; }
    @Override public String minecraftVersionId() { return "fake"; }
    @Override public String minecraftVersionName() { return "fake"; }
    @Override public OptionalInt buildNumber() { return OptionalInt.empty(); }
    @Override public Instant buildTime() { return Instant.EPOCH; }
    @Override public Optional<String> gitBranch() { return Optional.empty(); }
    @Override public Optional<String> gitCommit() { return Optional.empty(); }
    @Override public String asString(StringRepresentation r) { return "fake"; }
}
