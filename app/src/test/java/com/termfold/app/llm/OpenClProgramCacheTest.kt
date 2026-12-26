package com.termfold.app.llm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class OpenClProgramCacheTest {

    @Test
    fun `opencl program cache environment points every alias at the persistent cache directory`() {
        val path = "/data/user/0/com.akn.shellforge/cache/opencl_cache"
        val env = OpenClProgramCache.environment(path)
        assertEquals(path, env[OpenClProgramCache.KERNEL_CACHE_ENV])
        assertEquals("GGML_OPENCL_KERNEL_CACHE_DIR", OpenClProgramCache.KERNEL_CACHE_ENV)
        assertTrue(env.containsKey("GGML_OPENCL_CACHE_DIR"))
        assertTrue(env.containsKey("CL_CACHE_DIR"))
        assertTrue(env.containsKey("XDG_CACHE_HOME"))
        assertTrue(env.containsKey("TMPDIR"))
        assertEquals(
            setOf(
                "GGML_OPENCL_KERNEL_CACHE_DIR",
                "GGML_OPENCL_CACHE_DIR",
                "CL_CACHE_DIR",
                "XDG_CACHE_HOME",
                "TMPDIR",
            ),
            OpenClProgramCache.CACHE_ENV_KEYS.toSet(),
        )
        assertEquals(setOf(path), env.values.toSet())
        assertEquals("opencl_cache", OpenClProgramCache.CACHE_SUBDIR)

        val source = listOf(
            File("src/main/java/com/termfold/app/llm/OpenClProgramCache.kt"),
            File("app/src/main/java/com/termfold/app/llm/OpenClProgramCache.kt"),
        ).first { it.isFile }.readText()
        assertTrue(source.contains("File(context.cacheDir, CACHE_SUBDIR)"))
        assertTrue(source.contains("Os.setenv(name, value, true)"))
    }

    @Test
    fun `local_llm service configures opencl cache before creating the engine manager`() {
        val service = listOf(
            File("src/main/java/com/termfold/app/llm/LocalLlmService.kt"),
            File("app/src/main/java/com/termfold/app/llm/LocalLlmService.kt"),
        ).first { it.isFile }.readText()
        val configureAt = service.indexOf("OpenClProgramCache.configure(applicationContext)")
        val engineAt = service.indexOf("engineManager = LocalEngineManager(this)")
        assertTrue("LocalLlmService must configure the OpenCL cache", configureAt >= 0)
        assertTrue("OpenCL cache must be configured before engine creation", engineAt > configureAt)
    }
}
