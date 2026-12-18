// IUserService.aidl
package com.wwgtr.emoji;

import com.wwgtr.emoji.CommandResult;

interface IUserService {
    // Called by Shizuku when the remote user-service process is being destroyed.
    void destroy() = 16777114;

    void exit() = 1;

    // Run a shell command inside the Shizuku user-service process (shell uid 2000,
    // or root uid 0 if Shizuku was started as root). Returns a structured result.
    CommandResult exec(String command, int timeoutMs) = 2;

    // Report the uid/user the service runs as, so the app can tell shell vs root.
    String whoami() = 3;

    // Stream a file from the app (via fd, so size is unlimited) into a path the
    // privileged process can reach, e.g. /data/local/tmp. Returns bytes written or <0.
    long writeFromFd(in ParcelFileDescriptor src, String dstPath, int chmodMode) = 4;
}
