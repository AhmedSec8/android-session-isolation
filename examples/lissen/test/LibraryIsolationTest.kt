package org.grakovne.lissen.isolation

import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.ahmedsec8.sessionisolation.EvidenceGap
import com.ahmedsec8.sessionisolation.SessionSubject
import com.ahmedsec8.sessionisolation.SyntheticFailure
import com.ahmedsec8.sessionisolation.SyntheticLogin
import com.ahmedsec8.sessionisolation.TestEnvironment
import com.ahmedsec8.sessionisolation.assertSessionIsolated
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import org.grakovne.lissen.channel.common.OperationError
import org.grakovne.lissen.channel.common.OperationResult
import org.grakovne.lissen.content.LissenMediaProvider
import org.grakovne.lissen.domain.RecentBook
import org.grakovne.lissen.viewmodel.LibraryViewModel
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** What the library screen shows of an account: the books somebody has listened to lately. */
data class Library(val books: List<RecentBook> = emptyList(), val updating: Boolean = false)

/**
 * Lissen’s library screen on a phone that two people use one after the other. The ViewModel is Lissen’s own and unchanged.
 * Only the server is made up, in the same way as in Lissen’s own tests.
 *
 * @param keepsModel false as in Lissen, where leaving for the sign-in screen removes the library screen and its ViewModel
 *   (AppNavigationService.showLogin). True shows what this protects from.
 */
private class LibraryScreen(private val environment: TestEnvironment<Library>, private val keepsModel: Boolean) : SessionSubject<Library> {
    private val shown = environment.stateFlow(Library(), Library::updating) { it.books.joinToString { book -> book.title } }
    private val changes = MutableStateFlow(0L)
    private val store = ViewModelStore()
    private var token = ""
    private var model: LibraryViewModel? = null
    private var screen: Job? = null

    private val server = mockk<LissenMediaProvider>(relaxed = true) {
        every { finishedChanges } returns changes
        coEvery { fetchRecentListenedBooks(any()) } coAnswers {
            try {
                OperationResult.Success(listOf(book(environment.backend.respond(token))))
            } catch (failure: SyntheticFailure) {
                OperationResult.Error(OperationError.NetworkError, failure.message)
            }
        }
    }

    override fun signIn(login: SyntheticLogin) {
        token = login.token
        val factory = viewModelFactory { initializer { LibraryViewModel(server, mockk(relaxed = true), mockk(relaxed = true)) } }
        val opened = ViewModelProvider.create(store, factory)[LibraryViewModel::class]
        environment.follow(opened.viewModelScope)
        screen = environment.scope.launch { combine(opened.recentBooks, opened.recentBookUpdating, ::Library).collect { shown.value = it } }
        model = opened
    }

    override fun signOut() {
        screen?.cancel()
        if (!keepsModel) store.clear()
        model = null
        shown.value = Library()
    }

    override fun requestData() {
        changes.value++
        model!!.refreshOnFinishedChange { }
    }

    override fun exposedState() = model?.let { Library(it.recentBooks.value, it.recentBookUpdating.value) } ?: Library()

    private fun book(title: String) = RecentBook("1", title, null, null, null, null)
}

class LibraryIsolationTest {
    // Lissen says nothing when this list cannot be loaded, and keeps the one it has.
    private val accepted = setOf(EvidenceGap.ERROR_NOT_OBSERVED)

    @Test
    fun `the library of one account never reaches the next one`() =
        assertSessionIsolated(accepted = accepted) { LibraryScreen(it, keepsModel = false) }

    @Test
    fun `it would, if the screen kept its model`() {
        val failure = assertThrows(AssertionError::class.java) {
            assertSessionIsolated(accepted = accepted) { LibraryScreen(it, keepsModel = true) }
        }
        assertTrue("FAIL AFTER_NEXT_LOAD" in failure.message!!)
    }
}
