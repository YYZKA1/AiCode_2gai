// Shizuku UserService interface: runs in shell (uid 2000) process, executes shell commands for the app.
// Returns Bundle: output(String) command output, exitCode(int) exit code (negative on timeout/error).
package com.aicode.feature.agent.domain.shizuku;

import android.os.Bundle;

interface IShizukuShellService {
    // Shizuku reserved destroy entry: transaction code fixed (aidl writes 16777114, service side actually calls 16777115),
    // triggered on unbindUserService(remove=true); implementation should terminate process. Do not modify.
    void destroy() = 16777114;

    Bundle exec(String command, int timeoutMs) = 1;
}
