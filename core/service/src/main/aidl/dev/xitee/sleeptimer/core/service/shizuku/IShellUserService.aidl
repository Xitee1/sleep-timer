// Interface of the Shizuku user service that executes shell commands with
// shell-uid privileges. See ShellUserService for the implementation.
package dev.xitee.sleeptimer.core.service.shizuku;

import dev.xitee.sleeptimer.core.service.media.PlayingTrack;

interface IShellUserService {

    void destroy() = 16777114; // Destroy method defined by the Shizuku server

    // Runs the command and returns its exit code; negative values signal
    // timeout (-2) or failure to launch (-1).
    int exec(in String[] command, long timeoutMillis) = 1;

    // The playing song, or null when nothing is playing or its length or position
    // is unknown.
    PlayingTrack playingTrack() = 2;

    // Fades out every player on the media stream that is not in skipPlayerIds,
    // starting elapsedMillis into a fade of durationMillis. Returns the ids of the
    // players that carry the fade afterwards (skipPlayerIds included), or null when
    // the players can't be reached.
    int[] fadeOutPlayers(long durationMillis, long elapsedMillis, in int[] skipPlayerIds) = 3;

    // Ramps the listed players from their current fade level back to full volume.
    void fadeInPlayers(long durationMillis, in int[] playerIds) = 4;

    // Removes this app's fades from every player. Returns false when the players
    // can't be reached.
    boolean resetPlayers() = 5;
}
