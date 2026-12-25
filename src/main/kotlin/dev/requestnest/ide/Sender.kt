package dev.requestnest.ide

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.project.Project
import dev.requestnest.core.*
import java.util.concurrent.Future

class Outcome(val response: Response?, val error: String?, val checks: List<CheckResult>, val notes: List<String>)

/** One send: variables are read on the UI thread, the network runs in the background. */
class Job(project: Project, name: String, spec: RequestSpec, private val parents: List<Node>) {
    private val store = Store.get(project)
    private val spec = Json.copy(spec)
    private val auth = Json.copy(store.effectiveAuth(spec, parents))
    private val resolver = store.resolver(parents)
    private val title = name

    /** Blocking part. */
    fun execute(): Pair<Outcome, Map<String, String>> = try {
        val prepared = RequestBuilder.prepare(spec, auth, resolver)
        val res = store.engine.send(prepared, spec)
        val checks = Checks.run(spec.checks, res, resolver)
        val (values, problems) = Checks.capture(spec.captures, res)
        Outcome(res, null, checks, res.warnings + problems) to values
    } catch (e: Exception) {
        val missing = resolver.unresolved
        val hint = if (missing.isEmpty()) "" else "\nNo value for: " + missing.joinToString(", ") { "{{$it}}" }
        Outcome(null, Engine.describe(e) + hint, emptyList(), emptyList()) to emptyMap()
    }

    /** UI part: saves captured variables and history. */
    fun finish(outcome: Outcome, captured: Map<String, String>): Outcome {
        val problem = store.saveCaptured(captured, parents)
        outcome.response?.let { store.addHistory(HistoryEntry(System.currentTimeMillis(), title, it.status, it.millis, spec)) }
        val saved = if (captured.isEmpty() || problem != null) null else "Saved " + captured.keys.joinToString(", ") { "{{$it}}" }
        return Outcome(outcome.response, outcome.error, outcome.checks, outcome.notes + listOfNotNull(problem, saved))
    }

    fun start(done: (Outcome) -> Unit): Future<*> = ApplicationManager.getApplication().executeOnPooledThread {
        val (outcome, captured) = execute()
        ApplicationManager.getApplication().invokeLater({ done(finish(outcome, captured)) }, ModalityState.any())
    }
}
