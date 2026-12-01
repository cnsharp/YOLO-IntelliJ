package com.cnsharp.yolo.util

import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project

/**
 * Whether [project] is the IDE's "welcome screen" pseudo-project — the real `Project` instance that
 * 2026.x opens behind the welcome UI (`WelcomeScreenProjectSupportImpl - Opened the welcome screen
 * project`). It is NOT `isDefault`: it is a fully-fledged project with a base path, which is why the
 * earlier `project.isDefault` check never matched and the YOLO panel kept showing on welcome.
 *
 * The platform predicate is `WelcomeScreenProjectProvider.isWelcomeScreenProject(project)`, a static
 * (`@JvmStatic`) method available since 2025.2 (build 252). This plugin compiles for 2023.3, so the
 * lookup is reflective: on older IDEs, or if the module is not on our classloader, we return false —
 * there is no welcome-screen project concept there.
 */
object WelcomeProject {
    private val LOG = Logger.getInstance(WelcomeProject::class.java)

    private val isWelcomeScreenProject: java.lang.reflect.Method? = resolve()

    private fun resolve(): java.lang.reflect.Method? {
        val name = "com.intellij.openapi.wm.ex.WelcomeScreenProjectProvider"
        // Plain Java list, not Kotlin's sequenceOf/filterNotNull/distinct: those stdlib helpers are
        // compiled against Kotlin 2.3 (sequenceOf(Object)) but the 233 IDE ships an older stdlib
        // without that overload — plugin verification fails with "Method not found SequencesKt.sequenceOf".
        val loaders = ArrayList<ClassLoader>(2)
        WelcomeProject::class.java.classLoader?.let { loaders.add(it) }
        ClassLoader.getSystemClassLoader()?.let { if (it !in loaders) loaders.add(it) }
        for (loader in loaders) {
            val method = try {
                Class.forName(name, false, loader).getMethod("isWelcomeScreenProject", Project::class.java)
            } catch (e: Exception) {
                null
            }
            if (method != null) {
                LOG.info("YOLO: welcome-screen predicate resolved via ${loader.javaClass.name}")
                return method
            }
        }
        LOG.info("YOLO: welcome-screen predicate unavailable (pre-2026 IDE or module not visible)")
        return null
    }

    fun isWelcome(project: Project): Boolean =
        (isWelcomeScreenProject?.invoke(null, project) as? Boolean == true) || project.isDefault
}
