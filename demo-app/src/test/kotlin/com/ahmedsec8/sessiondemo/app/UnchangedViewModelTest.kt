package com.ahmedsec8.sessiondemo.app

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.ahmedsec8.sessionisolation.EvidenceGap
import com.ahmedsec8.sessionisolation.SessionSubject
import com.ahmedsec8.sessionisolation.SyntheticLogin
import com.ahmedsec8.sessionisolation.TestEnvironment
import com.ahmedsec8.sessionisolation.assertSessionIsolated
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * The other example from docs/METHOD.md: a ViewModel as most apps have it, with an ordinary viewModelScope and nothing in
 * it for a test. It does not ask whose answer it gets. What can protect the next user is that the app removes the screen
 * at sign-out, and its ViewModel with it.
 */
class UnchangedViewModelTest {
    data class Books(val titles: List<String> = emptyList(), val loading: Boolean = false)

    class BooksViewModel(private val load: suspend () -> List<String>) : ViewModel() {
        private val _state = MutableStateFlow(Books())
        val state = _state.asStateFlow()

        fun refresh() {
            _state.update { it.copy(loading = true) }
            viewModelScope.launch {
                try {
                    val titles = load()
                    _state.update { it.copy(titles = titles) }
                } catch (_: IOException) {
                    // The list stays as it is, and a snackbar says so.
                } finally {
                    _state.update { it.copy(loading = false) }
                }
            }
        }
    }

    private class BooksScreen(private val environment: TestEnvironment<Books>, private val removedAtSignOut: Boolean) : SessionSubject<Books> {
        private val shown = environment.stateFlow(Books(), Books::loading) { it.titles.joinToString() }
        private val store = ViewModelStore()
        private var token = ""
        private var model: BooksViewModel? = null
        private var screen: Job? = null

        override fun signIn(login: SyntheticLogin) {
            token = login.token
            val factory = viewModelFactory { initializer { BooksViewModel { listOf(environment.backend.respond(token)) } } }
            val opened = ViewModelProvider.create(store, factory)[BooksViewModel::class]
            environment.follow(opened.viewModelScope)
            screen = environment.scope.launch { opened.state.collect { shown.value = it } }
            model = opened
        }

        override fun signOut() {
            screen?.cancel()
            if (removedAtSignOut) store.clear()
            model = null
            shown.value = Books()
        }

        override fun requestData() = model!!.refresh()
        override fun exposedState() = model?.state?.value ?: Books()
    }

    /** The error is in a snackbar, which this state does not know. */
    private val accepted = setOf(EvidenceGap.ERROR_NOT_OBSERVED)

    @Test
    fun aScreenThatIsRemovedAtSignOutIsIsolated() = assertSessionIsolated(accepted = accepted) { BooksScreen(it, removedAtSignOut = true) }

    @Test
    fun theSameScreenLeaksIfItStays() {
        val failure = assertThrows(AssertionError::class.java) { assertSessionIsolated(accepted = accepted) { BooksScreen(it, removedAtSignOut = false) } }
        val lines = failure.message!!.lines()
        assertTrue(lines.first(), lines.first().endsWith(" failed."))
        assertTrue("FAIL AFTER_NEXT_LOAD: After the next user’s data has loaded" in lines)
        assertEquals("nothing left for the hint about scopes", 0, lines.count { it.startsWith("First of all") })
    }
}
