package com.bitperfect.player.sdk.plugin;

import com.bitperfect.player.sdk.plugin.dto.TrackRefDto;

interface IHostReceiverControllerV1 {
    oneway void playTrack(in TrackRefDto track, long startPositionMs);
    oneway void pause();
    oneway void resume();
    oneway void seek(long positionMs);
    oneway void setVolume(float volumeFraction);
    oneway void updateQueue(in List<TrackRefDto> tracks, int activeIndex);
    oneway void stop();
    oneway void prepareQueue(in List<TrackRefDto> tracks, int activeIndex, long startPositionMs, boolean autoplay);
    boolean setDeviceMuted(boolean isMuted);
    // API 10: false = unknown mode or older host; a mode sent before the plugin owns playback applies when it does, and the user's repeat returns when ownership ends.
    boolean setRepeatMode(int mode);

    const int REPEAT_OFF = 0;
    const int REPEAT_ONE = 1;
    const int REPEAT_ALL = 2;
}
