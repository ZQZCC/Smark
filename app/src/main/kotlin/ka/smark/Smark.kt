package ka.smark

import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam

class Smark : XposedModule() {
    override fun onModuleLoaded(param: ModuleLoadedParam) {
        hook(
            Class.forName("android.os.SystemProperties")
                .getDeclaredMethod("native_get_boolean", String::class.java, java.lang.Boolean.TYPE)
                .apply { isAccessible = true },
        ).intercept { chain ->
            if (chain.getArg(0) == "debug.hwui.force_dark") true else chain.proceed()
        }
    }
}
