package app.focal

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import app.focal.design.FocalAppIconVariant

/**
 * Upgrade-safe manager switching Focal's launcher icon across its 6 `<activity-alias>` entries
 * targeting `.BrowserActivity`.
 *
 * Always enables the [target] alias **before** disabling the remaining 5 aliases with
 * [PackageManager.DONT_KILL_APP], ensuring Android never observes zero active `LAUNCHER`
 * components during icon transitions.
 */
object FocalAppIconManager {

    internal fun interface ComponentStateWriter {
        fun setComponentEnabledSetting(
            componentName: ComponentName,
            newState: Int,
            flags: Int,
        )
    }

    fun getActiveVariant(context: Context): FocalAppIconVariant {
        val pm = context.packageManager
        val pkg = context.packageName
        for (variant in FocalAppIconVariant.entries) {
            val state = runCatching {
                pm.getComponentEnabledSetting(ComponentName(pkg, variant.aliasClassName))
            }.getOrDefault(PackageManager.COMPONENT_ENABLED_STATE_DEFAULT)
            if (state == PackageManager.COMPONENT_ENABLED_STATE_ENABLED) {
                return variant
            }
        }
        // When all aliases are in COMPONENT_ENABLED_STATE_DEFAULT, manifest android:enabled="true"
        // is strictly on .MainActivity (OBSIDIAN).
        return FocalAppIconVariant.OBSIDIAN
    }

    fun applyVariant(
        context: Context,
        target: FocalAppIconVariant,
    ): Boolean {
        val pm = context.packageManager
        return applyVariantInternal(
            packageName = context.packageName,
            target = target,
            writer = ComponentStateWriter { component, state, flags ->
                pm.setComponentEnabledSetting(component, state, flags)
            },
        )
    }

    internal fun applyVariantInternal(
        packageName: String,
        target: FocalAppIconVariant,
        writer: ComponentStateWriter,
    ): Boolean {
        // Step 1: Enable the target launcher alias FIRST so there is never a zero-launcher window.
        val targetComponent = ComponentName(packageName, target.aliasClassName)
        val enableResult = runCatching {
            writer.setComponentEnabledSetting(
                componentName = targetComponent,
                newState = PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                flags = PackageManager.DONT_KILL_APP,
            )
        }
        if (enableResult.isFailure) return false

        // Step 2: Disable all other 5 aliases using DONT_KILL_APP.
        for (variant in FocalAppIconVariant.entries) {
            if (variant == target) continue
            runCatching {
                writer.setComponentEnabledSetting(
                    componentName = ComponentName(packageName, variant.aliasClassName),
                    newState = PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                    flags = PackageManager.DONT_KILL_APP,
                )
            }
        }
        return true
    }
}
