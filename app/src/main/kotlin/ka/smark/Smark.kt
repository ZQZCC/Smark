package ka.smark

import io.github.libxposed.api.XposedInterface.Hooker
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.HotReloadedParam
import io.github.libxposed.api.XposedModuleInterface.HotReloadingParam
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam
import java.lang.reflect.Method

class Smark : XposedModule() {
    override fun onModuleLoaded(param: ModuleLoadedParam) {
        installForceDarkHook()
    }

    override fun onHotReloading(param: HotReloadingParam) = true

    override fun onHotReloaded(param: HotReloadedParam) {
        val method = forceDarkMethod()
        val oldHandle = param.oldHookHandles.firstOrNull {
            it.id == HOOK_ID || it.executable == method
        }

        oldHandle?.replaceHook(HOOKER) ?: installForceDarkHook(method)
        param.oldHookHandles
            .filter { it !== oldHandle }
            .forEach { it.unhook() }
    }

    private fun installForceDarkHook(method: Method = forceDarkMethod()) =
        hook(method)
            .setId(HOOK_ID)
            .intercept(HOOKER)

    private fun forceDarkMethod() =
        Class.forName("android.os.SystemProperties")
            .getDeclaredMethod("native_get_boolean", String::class.java, java.lang.Boolean.TYPE)
            .apply { isAccessible = true }

    private companion object {
        const val HOOK_ID = "ka.smark.force_dark"
        const val PROPERTY = "debug.hwui.force_dark"

        val HOOKER = Hooker { chain ->
            if (chain.getArg(0) == PROPERTY) true else chain.proceed()
        }
    }
}
