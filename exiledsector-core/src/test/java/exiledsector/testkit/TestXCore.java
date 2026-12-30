package exiledsector.testkit;

import com.fs.starfarer.api.BaseModPlugin;
import com.fs.starfarer.api.EveryFrameScript;
import com.fs.starfarer.api.GameState;
import com.fs.starfarer.api.Global;
import exiledsector.compat.OptionalApi;
import exiledsector.compat.XCoreJobsCompat;

import java.io.IOException;
import java.lang.reflect.Field;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Run the real optional plugin in a separate script loader, without starting its combat agent. */
public final class TestXCore implements AutoCloseable {
    private final URLClassLoader loader;
    private final boolean active;
    private BaseModPlugin plugin;
    private EveryFrameScript pump;

    /*
     * @sps test-xcore.open
     * @what Configure the requested absent, legacy, disabled or active campaign and check availability against the actual script loader.
     * @params game - Open campaign fixture owned by the caller.
     * @sideEffects Reads test properties, resets optional handles, configures game mocks and optionally loads a local plugin and exercises a worker.
     * @throws Exception - The configured JAR cannot be loaded or waiting for the probe is interrupted.
     * @throws AssertionError - The API, worker or callback behavior differs from the requested configuration.
     */
    public TestXCore(TestGame game) throws Exception {
        OptionalApi.resetAll();
        String jar = System.getProperty("xcore.test.jar");
        String mode = System.getProperty("xcore.test.mode", jar == null ? "absent" : "active");
        active = mode.equals("active");
        if (mode.equals("absent")) {
            loader = null;
            assertFalse(XCoreJobsCompat.available());
            return;
        }
        assertTrue(active || mode.equals("disabled") || mode.equals("legacy"), "Unknown xcore.test.mode");
        assertNotNull(jar, "Set xcore.test.jar to the plugin JAR");
        loader = new URLClassLoader(new URL[]{Path.of(jar).toUri().toURL()}, TestXCore.class.getClassLoader());
        try {
            game.enableMods("xcore");
            when(game.settings().getScriptClassLoader()).thenReturn(loader);
            when(game.settings().getGameVersion()).thenReturn("0.98.5a-RC10");
            when(game.settings().getInt("xcoreJobThreads")).thenReturn(active ? 0 : -1);
            game.global().when(Global::getCurrentState).thenReturn(GameState.CAMPAIGN);
            doAnswer(call -> {
                pump = call.getArgument(0);
                return null;
            }).when(game.sector()).addTransientScript(any());
            plugin = (BaseModPlugin) loader.loadClass("xcore.XCorePlugin").getConstructor().newInstance();
            reload();
            assertEquals(!mode.equals("legacy"), XCoreJobsCompat.available());
            Thread owner = Thread.currentThread();
            Thread[] threads = new Thread[2];
            var probe = XCoreJobsCompat.trySubmit(Thread::currentThread, worker -> {
                threads[0] = worker;
                threads[1] = Thread.currentThread();
            }, error -> fail(error));
            assertEquals(active, probe.isPresent());
            if (active) {
                until(probe.orElseThrow()::isDone);
                assertNotNull(threads[0]);
                assertNotSame(owner, threads[0]);
                assertSame(owner, threads[1]);
            }
        } catch (Exception | Error e) {
            OptionalApi.resetAll();
            loader.close();
            throw e;
        }
    }

    /*
     * @sps test-xcore.active
     * @what Report whether the fixture expects real worker dispatch.
     * @params none
     * @sideEffects none
     * @returns True only for the active plugin run.
     */
    public boolean active() {
        return active;
    }

    /*
     * @sps test-xcore.reload
     * @what Model a campaign reload and the first frame after it.
     * @params none
     * @sideEffects Invalidates existing jobs and captures the new transient script when present.
     */
    public void reload() {
        if (plugin != null) {
            plugin.onGameLoad(false);
            frame();
        }
    }

    /*
     * @sps test-xcore.frame
     * @what Advance the captured xCORE campaign script if installed.
     * @params none
     * @sideEffects Dispatches queued calculations and delivers completed callbacks on this test thread.
     */
    public void frame() {
        if (pump != null) pump.advance(0f);
    }

    /*
     * @sps test-xcore.until
     * @what Advance simulated campaign frames until the given observation holds or the test times out.
     * @params condition - Completion check evaluated on the test thread.
     * @sideEffects Runs callbacks and briefly sleeps between frames.
     * @throws InterruptedException - The test thread is interrupted while sleeping.
     * @throws AssertionError - The condition remains false for ten seconds.
     */
    public void until(BooleanSupplier condition) throws InterruptedException {
        long start = System.nanoTime();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() - start > TimeUnit.SECONDS.toNanos(10)) fail("Missing xCORE completion");
            frame();
            if (!condition.getAsBoolean()) Thread.sleep(1);
        }
    }

    /*
     * @sps test-xcore.close
     * @what Invalidate outstanding work and release the optional script loader.
     * @params none
     * @sideEffects Simulates a campaign reload, clears cached method handles and closes the local JAR if opened.
     * @throws IOException - The loader could not close its resources.
     */
    @Override
    public void close() throws IOException {
        if (loader != null) {
            try {
                reload();
            } finally {
                OptionalApi.resetAll();
                loader.close();
            }
        }
    }

    /*
     * @sps test-xcore.inspect
     * @what Observe the integration state in tests without adding production accessors.
     * @params target - Instance to inspect.
     * @params name - Declared field to read.
     * @sideEffects Enables reflective access on the local field descriptor.
     * @returns The stored value, including null for an unset field.
     * @throws ReflectiveOperationException - The named field is missing or inaccessible.
     * @throws AssertionError - The expected instance is missing.
     */
    public static Object field(Object target, String name) throws ReflectiveOperationException {
        assertNotNull(target, "missing owner of " + name);
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(target);
    }
}
