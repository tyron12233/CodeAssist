package dev.ide.core.debug

import dev.ide.build.InterpretRunRequest
import dev.ide.debug.jdwp.JdwpVm

/**
 * The debug sessions of a project: what happens once a debugged program's VM is attached. For now it lets the
 * program run; breakpoints, stepping and inspection hook in here.
 */
class DebugSessions {
    @Volatile
    var active: JdwpVm? = null
        private set

    /** [vm] is attached and still suspended at its start. */
    fun attached(vm: JdwpVm, request: InterpretRunRequest) {
        active = vm
        vm.resumeAll()
    }

    fun detached(vm: JdwpVm) {
        if (active === vm) active = null
    }
}
