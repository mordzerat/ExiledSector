package exiledsector.compat;

import exiledsector.ExiledSector;
import org.apache.log4j.Level;
import org.apache.log4j.Logger;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.function.Consumer;

public final class XCoreJobsCompat {

    private static final String JOBS = "xcore.XCoreJobs";
    private static final String JOB = JOBS + "$Job";
    private static final ApiMember VERSION = ApiMember.staticMethod(JOBS, "apiVersion", ApiMember.INT);
    private static final ApiMember SUBMIT = ApiMember.staticMethod(JOBS, "trySubmit", Optional.class.getName(),
            String.class.getName(), Callable.class.getName(), Consumer.class.getName(), Consumer.class.getName());
    private static final ApiMember CANCEL = ApiMember.instanceMethod(JOB, "cancel", ApiMember.BOOLEAN);
    private static final ApiMember CANCELLED = ApiMember.instanceMethod(JOB, "isCancelled", ApiMember.BOOLEAN);
    private static final ApiMember DONE = ApiMember.instanceMethod(JOB, "isDone", ApiMember.BOOLEAN);
    private static final OptionalApi API = new OptionalApi(List.of(VERSION, SUBMIT, CANCEL, CANCELLED, DONE),
            Logger.getLogger(XCoreJobsCompat.class), Level.WARN, "Could not access the xCORE jobs API",
            OptionalApi.RuntimeFailure.RETRY_NEXT_CALL);

    /*
     * @sps xcore-jobs.constructor
     * @what Restrict construction of the static xCORE bridge.
     * @params none
     * @sideEffects none
     */
    private XCoreJobsCompat() {
    }

    /*
     * @sps xcore-jobs.available
     * @what Check whether the enabled xCORE mod exposes the supported jobs interface.
     * @params none
     * @pre Call on the game thread.
     * @sideEffects Reads mod settings, resolves and caches method handles and may log an API failure.
     * @returns True for a resolvable API version 1. The scheduler can still decline work.
     */
    public static boolean available() {
        return CompatTarget.isModEnabled("xcore") && CompatTarget.classExists(JOBS)
                && API.call(api -> (int) api.handle(VERSION).invoke() == 1, false);
    }

    /*
     * @sps xcore-jobs.submit
     * @what Offer a background calculation to xCORE under Exiled Sector's mod ID.
     * @params work - Calculation over immutable input, with no access to live game state.
     * @params success - Game-thread callback for the computed result.
     * @params failure - Game-thread callback for an exception thrown by the calculation.
     * @pre Submit on the game thread and recheck result relevance before applying it.
     * @sideEffects Checks API availability and may enqueue work or log an API failure. Cancellation suppresses pending callbacks.
     * @returns A handle for an accepted job, or empty if unavailable, refused or submission failed.
     */
    public static <T> Optional<Job> trySubmit(Callable<T> work, Consumer<T> success, Consumer<Throwable> failure) {
        if (!available()) return Optional.empty();
        return API.call(api -> {
            Optional<?> accepted = (Optional<?>) api.handle(SUBMIT).invoke(ExiledSector.MOD_ID, work, success, failure);
            return accepted.map(Job::new);
        }, Optional.empty());
    }

    public static final class Job {
        private final Object ticket;

        /*
         * @sps xcore-job.wrap
         * @what Wrap an accepted job without linking the mod to xCORE classes.
         * @params ticket - Handle returned by the current xCORE jobs API.
         * @sideEffects Retains the handle for cancellation and status checks.
         */
        private Job(Object ticket) {
            this.ticket = ticket;
        }

        /*
         * @sps xcore-job.cancel
         * @what Suppress delivery before either callback has begun.
         * @params none
         * @pre Call on the game thread.
         * @sideEffects Requests cancellation without interrupting a running calculation. API failures may be logged.
         * @returns True only when this request successfully cancelled the job.
         */
        public boolean cancel() {
            return API.call(api -> (boolean) api.handle(CANCEL).invoke(ticket), false);
        }

        /*
         * @sps xcore-job.cancelled
         * @what Determine whether to discard the pending request.
         * @params none
         * @pre Call on the game thread.
         * @sideEffects May log an API failure.
         * @returns True if cancelled or if the handle can no longer be queried.
         */
        public boolean isCancelled() {
            return API.call(api -> (boolean) api.handle(CANCELLED).invoke(ticket), true);
        }

        /*
         * @sps xcore-job.done
         * @what Check whether to stop waiting for callback delivery.
         * @params none
         * @pre Call on the game thread.
         * @sideEffects May log an API failure.
         * @returns True after cancellation or callback completion, or if the handle cannot be queried.
         */
        public boolean isDone() {
            return API.call(api -> (boolean) api.handle(DONE).invoke(ticket), true);
        }
    }
}
