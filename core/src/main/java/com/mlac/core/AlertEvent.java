package com.mlac.core;

public record AlertEvent(
    java.util.UUID playerId,
    String playerName,
    float windowProb,
    float aggScore,
    float buffer,
    float pingMs,
    float serverMspt,
    String category,
    long timestampMs
) {}
