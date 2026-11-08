package com.backend.version.dto;

public record VersionResponse(
        int minAndroidVersionCode,
        int latestAndroidVersionCode
) {}
