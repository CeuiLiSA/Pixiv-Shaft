import javax.inject.Inject
import org.gradle.api.logging.Logging
import org.gradle.api.services.BuildService
import org.gradle.api.services.BuildServiceParameters
import org.gradle.build.event.BuildEventsListenerRegistry
import org.gradle.tooling.events.FinishEvent
import org.gradle.tooling.events.OperationCompletionListener
import org.gradle.tooling.events.task.TaskFailureResult
import org.gradle.tooling.events.task.TaskFinishEvent
import org.gradle.tooling.events.task.TaskSkippedResult
import org.gradle.tooling.events.task.TaskSuccessResult

abstract class CiTaskTimings implements BuildService<CiTaskTimings.Parameters>, OperationCompletionListener, AutoCloseable {
    interface Parameters extends BuildServiceParameters {
        Property<String> getInvocation()
    }

    private final List<TaskFinishEvent> completed = []

    @Override
    void onFinish(FinishEvent event) {
        if (event instanceof TaskFinishEvent) {
            completed.add(event)
        }
    }

    private static long duration(TaskFinishEvent event) {
        event.result.endTime - event.result.startTime
    }

    private static String outcome(TaskFinishEvent event) {
        def result = event.result
        if (result instanceof TaskSuccessResult) {
            if (result.fromCache) return 'FROM-CACHE'
            return result.upToDate ? 'UP-TO-DATE' : 'EXECUTED'
        }
        if (result instanceof TaskSkippedResult) return result.skipMessage
        if (result instanceof TaskFailureResult) return 'FAILED'
        return 'UNKNOWN'
    }

    @Override
    void close() {
        completed.sort { a, b ->
            (CiTaskTimings.duration(b) <=> CiTaskTimings.duration(a)) ?: (a.descriptor.taskPath <=> b.descriptor.taskPath)
        }
        def heading = "Gradle task timing — Top 10 (${parameters.invocation.get()})"
        def lines = [
            '| Task | Elapsed (s) | Outcome |',
            '| --- | ---: | --- |',
        ]
        completed.take(10).each { event ->
            def seconds = String.format(Locale.ROOT, '%.3f', CiTaskTimings.duration(event) / 1000.0d)
            lines.add("| `${event.descriptor.taskPath}` | ${seconds} | ${CiTaskTimings.outcome(event)} |".toString())
        }
        def table = lines.join('\n')
        def logger = Logging.getLogger(CiTaskTimings)
        logger.quiet("\n${heading}\n${table}\n")
        def summary = System.getenv('GITHUB_STEP_SUMMARY')
        if (summary) {
            try {
                new File(summary).append("### ${heading}\n\n${table}\n\n", 'UTF-8')
            } catch (IOException error) {
                logger.warn("Could not append Gradle task timings to the job summary: ${error.message}")
            }
        }
    }
}

abstract class CiTaskTimingsPlugin implements Plugin<Gradle> {
    @Inject
    abstract BuildEventsListenerRegistry getEvents()

    @Override
    void apply(Gradle gradle) {
        if (gradle.parent != null) return

        def invocation = gradle.startParameter.taskNames.join(' ')
        if (gradle.startParameter.refreshDependencies) invocation += ' --refresh-dependencies'
        def timings = gradle.sharedServices.registerIfAbsent('ciTaskTimings', CiTaskTimings) {
            parameters.invocation.set(invocation ?: 'default tasks')
        }
        events.onTaskCompletion(timings)
    }
}

apply plugin: CiTaskTimingsPlugin
