package com.musicplayer.scamusica.util;

public enum Utility {

    // Local Backend API URL (port 5010 from sca-musica/.env):
    // BASE_URL("http://localhost:5010"),
    // Remote URLs (uncomment when switching back to live/cloud):
//    BASE_URL("https://apilive.scamusica.com"),
     BASE_URL("https://api.scamusica.com"),
    // BASE_URL("https://rtas5010.elb.cisinlive.com"),

    MUSIC_PATH("/public/music/"),
    API_SONGS_ENDPOINT("/api/songs/player"),
    DEFAULT_SEQUENCE_ENDPOINT("/api/songs/player/default-sequence"),

    // Filepath Base URL (can be localhost:5010 or CloudFront):
    // FILEPATH_BASE_URL("http://localhost:5010"),
    FILEPATH_BASE_URL("https://dndzskblsl1f7.cloudfront.net"),

    VERIFY_LICENSE_CODE("/api/auth/verify-license-code"),
    PLAYER_HEARTBEAT("/api/player/heartbeat"),
    LOG_SYNC_ENDPOINT("/api/logs/sync"),
    SUPPORT_URL("https://scamusica.com/support");

    private final String value;

    Utility(String value) {
        this.value = value;
    }

    public String get() {
        return value;
    }

}
