package app.phrasematch.http

import jakarta.servlet.DispatcherType
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import java.time.Duration
import org.springframework.boot.web.servlet.FilterRegistrationBean
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.Ordered
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor
import org.springframework.web.multipart.MultipartHttpServletRequest
import org.springframework.web.multipart.MultipartResolver
import org.springframework.web.servlet.AsyncHandlerInterceptor
import org.springframework.web.servlet.config.annotation.AsyncSupportConfigurer
import org.springframework.web.servlet.config.annotation.InterceptorRegistry
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer

/**
 * The HTTP-side bounds poc-plan §6 puts on serving: MVC's async support runs on
 * a fixed pool of [STREAM_WORKERS] workers with a queue of [STREAM_QUEUE_CAPACITY]
 * waiting submissions, and an open stream lives at most [STREAM_TIMEOUT] — §6's
 * "the stream to ten seconds on the server".
 *
 * Both bounds have one owner. The pool is a bean handed to MVC's async support
 * *and* injected into [LookupController], which submits each lookup run to it,
 * so the submissions and MVC's own async dispatching share one bounded set of
 * threads; its default rejection policy aborts rather than blocking the
 * submitter, which is §6's "refuse overload rather than accumulate unbounded
 * work" — and because the controller submits before the stream opens, a
 * refusal is a before-the-stream `busy` answer. Declaring this bean also
 * replaces MVC's default per-request executor and backs Boot's
 * `applicationTaskExecutor` off, so the process has exactly the one executor
 * §6 asks for. The timeout is set on MVC's async support and, per request, on
 * each emitter the controller creates.
 *
 * The other two beans scope the request layer to this API: [apiRequestGuard]
 * registers the §2/§4 request guard for the API tree only — `/health` stays
 * the unguarded local probe it is defined as — ahead of every application
 * filter, and [multipartResolver] keeps the servlet container from parsing a
 * multipart body before a route has answered its media type, because this
 * API's bodies are JSON (§4).
 *
 * The registered interceptor [addInterceptors] adds is the MVC side of the
 * lookup stream's leash ([LookupStreamReadinessInterceptor]): it tells each
 * submitted [LookupStreamJob] when its exchange is really ready to be written
 * to, and cancels jobs whose exchange ended before async ever started.
 */
@Configuration
class StreamingHttpConfiguration : WebMvcConfigurer {

    override fun configureAsyncSupport(configurer: AsyncSupportConfigurer) {
        configurer.setTaskExecutor(streamWorkers())
        configurer.setDefaultTimeout(STREAM_TIMEOUT.toMillis())
    }

    /**
     * The one interceptor MVC runs for these routes: the lookup stream's
     * readiness signal. Chain order is reverse invocation order for
     * async-start hooks, so it is registered first — its "the exchange is
     * ready" count-down is then the last such hook to run, and a test can
     * register one behind it to pause exactly that boundary.
     */
    override fun addInterceptors(registry: InterceptorRegistry) {
        registry.addInterceptor(LookupStreamReadinessInterceptor()).order(READINESS_INTERCEPTOR_ORDER)
    }

    /**
     * The bounded streaming pool §6 asks for: four workers, a queue of eight,
     * refusal beyond that. The queue is deliberately short — a submission
     * waiting eight deep is already waiting longer than §6 gives the client for
     * the whole lookup — so the honest answer to a thirteenth concurrent
     * submission is the `busy` envelope, not a place in line.
     */
    @Bean
    fun streamWorkers(): ThreadPoolTaskExecutor = ThreadPoolTaskExecutor().apply {
        setThreadNamePrefix("sse-stream-")
        corePoolSize = STREAM_WORKERS
        maxPoolSize = STREAM_WORKERS
        queueCapacity = STREAM_QUEUE_CAPACITY
    }

    /**
     * The §2/§4 request guard, mapped to the API tree — the one place that
     * decides which requests the guard sees (see [ApiRequestGuard]).
     *
     * `asyncSupported` is set because the lookup route starts MVC async request
     * processing, which a non-async-supported filter would make the container
     * refuse; [ApiRequestGuard] still inspects every request exactly once
     * because [org.springframework.web.filter.OncePerRequestFilter] skips the
     * async dispatch that later closes the stream.
     *
     * Its place in the chain (§4's cap as the first reader of a PUT/PATCH/DELETE
     * body) is not left to ordering alone: Boot's default form-content filter is
     * switched off at this boundary by `spring.mvc.formcontent.filter.enabled` in
     * `application.yml`, so a urlencoded body this API refuses on its media type
     * is neither decoded nor decoded-*failed* ahead of the route — the same
     * treatment [multipartResolver] gives `multipart/form-data`, because the
     * guard's cap and the controller's media-type verdict are §4's first
     * decisions about a body, not a decoder's.
     */
    @Bean
    fun apiRequestGuard(): FilterRegistrationBean<ApiRequestGuard> =
        FilterRegistrationBean(ApiRequestGuard()).apply {
            addUrlPatterns(API_URL_PATTERN, API_V2_URL_PATTERN)
            setAsyncSupported(true)
            setOrder(API_GUARD_ORDER)
        }

    /**
     * A [MultipartResolver] that reports no request as multipart, declared
     * under the name MVC looks for so Boot's standard resolver backs off.
     *
     * Spring's default arrangement has `DispatcherServlet` hand every
     * `multipart/form-data` request to the container's part parser before
     * handler mapping runs — parsing a body this API refuses on its media type
     * at all, under container limits that are not §4's, and behind the body
     * cap's buffered copy. With this resolver the request arrives at the
     * controller untouched, and the controller's `unsupported_media_type`
     * refusal (§4's ordering: malformed, oversized, and unsupported-media
     * requests fail before the route runs) is the server's first decision
     * about the body.
     */
    @Bean
    fun multipartResolver(): MultipartResolver = JsonBodiesOnlyResolver

    companion object {
        /** §6: four bounded MVC streaming workers. */
        const val STREAM_WORKERS: Int = 4

        /** §6: a short queue of eight behind them. */
        const val STREAM_QUEUE_CAPACITY: Int = 8

        /**
         * The capacity a submission is measured against: everything this pool
         * can hold running and waiting at once. Beyond it the pool refuses.
         */
        const val STREAM_CAPACITY: Int = STREAM_WORKERS + STREAM_QUEUE_CAPACITY

        /** §6: the server keeps an open stream for at most ten seconds. */
        val STREAM_TIMEOUT: Duration = Duration.ofSeconds(10)

        /** The v1 route tree [ApiRequestGuard] is registered for: all of `/api/v1`. */
        const val API_URL_PATTERN: String = "/api/v1/*"

        /**
         * The v2 route tree, registered for the same guard alongside v1:
         * GH-155 keeps the loopback Host/Origin check and the §4 body cap as
         * a network boundary of their own, so every `/api/v2` route passes
         * the same guard before its controller runs. (The history route left
         * this tree in GH-289; the tree stays registered for the routes that
         * remain in it.) Session authentication is an additional check on top
         * of this boundary, never a replacement for it.
         */
        const val API_V2_URL_PATTERN: String = "/api/v2/*"

        /**
         * First in the filter chain: ahead of Boot's ordered filters — so §4's cap
         * reads a PUT/PATCH/DELETE body before any filter does, and Host and Origin
         * are checked before anything touches the request. The one Boot filter that
         * would itself have read such a body, the form-content decoder (at
         * `Ordered.HIGHEST_PRECEDENCE + 2`), is disabled at this boundary by
         * `spring.mvc.formcontent.filter.enabled` in `application.yml` rather than
         * merely ordered behind the guard, so the guard is the first reader of a
         * urlencoded body by configuration and not by a two-slot margin.
         */
        const val API_GUARD_ORDER: Int = Ordered.HIGHEST_PRECEDENCE

        /**
         * First in the MVC interceptor chain — which puts this interceptor's
         * readiness count-down *last* among async-start hooks, because MVC
         * invokes `afterConcurrentHandlingStarted` in reverse chain order:
         * a job never starts while any interceptor is still finishing its
         * work at the start of async.
         */
        const val READINESS_INTERCEPTOR_ORDER: Int = Ordered.HIGHEST_PRECEDENCE
    }
}

/**
 * The MVC-side half of a lookup stream's leash (see [LookupStreamJob]).
 * It sits first in the interceptor chain, which the reverse-order invocation
 * of async-start hooks turns into "releases the job last".
 *
 * `afterConcurrentHandlingStarted` is MVC's own "the initial dispatch is
 * done, async is running" hook: by the time it runs, the handler returned,
 * the `ResponseEntity`'s status and headers were applied, and the
 * `ResponseBodyEmitter` was initialized — so a send from here on is a real
 * write and flush, not an entry in Spring's early-send buffer, and counting
 * the job's [ready][LookupStreamJob.ready] latch down is exactly the signal
 * that makes §4's preview-before-completion a property of the bytes.
 *
 * `afterCompletion` closes the other hole: an exchange that ends on the
 * initial dispatch — a refusal after the job was stored, or an async start
 * that never happened — never runs the emitter callbacks and never dispatches
 * again, so without this the submitted job would sit in the pool's queue
 * until a worker wasted itself on the discard. The dispatch-type test keeps
 * this to the initial dispatch: async completions and timeout dispatches
 * reach `afterCompletion` with `DispatcherType.ASYNC`, and there the emitter
 * callbacks have already cancelled the job.
 */
private class LookupStreamReadinessInterceptor : AsyncHandlerInterceptor {

    override fun afterConcurrentHandlingStarted(
        request: HttpServletRequest,
        response: HttpServletResponse,
        handler: Any,
    ) {
        lookupStreamJob(request)?.ready?.countDown()
    }

    override fun afterCompletion(
        request: HttpServletRequest,
        response: HttpServletResponse,
        handler: Any,
        ex: Exception?,
    ) {
        if (request.dispatcherType == DispatcherType.REQUEST) {
            lookupStreamJob(request)?.cancel()
        }
    }

    private fun lookupStreamJob(request: HttpServletRequest): LookupStreamJob? =
        request.getAttribute(LOOKUP_STREAM_JOB_ATTRIBUTE) as? LookupStreamJob
}

/**
 * The resolver [StreamingHttpConfiguration.multipartResolver] publishes: MVC
 * asks `isMultipart` before it resolves anything, so with this bean no
 * request is ever handed to the container's part parser and
 * [resolveMultipart] is unreachable by contract.
 */
private object JsonBodiesOnlyResolver : MultipartResolver {
    override fun isMultipart(request: HttpServletRequest): Boolean = false

    override fun resolveMultipart(request: HttpServletRequest): MultipartHttpServletRequest =
        throw UnsupportedOperationException("the PhraseMatch API consumes JSON bodies only")

    override fun cleanupMultipart(request: MultipartHttpServletRequest) = Unit
}
