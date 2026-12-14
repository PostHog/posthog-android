package com.posthog.android.sample.appfunctions

import androidx.appfunctions.AppFunctionDeclaration
import androidx.appfunctions.AppFunctionInvalidArgumentException
import androidx.appfunctions.AppFunctionService
import androidx.appfunctions.AppFunctionServiceEntryPoint
import com.posthog.PostHog
import com.posthog.android.appfunctions.captureAppFunction
import kotlinx.coroutines.delay

/** androidx path: KSP generates NotesAppFunctionService and assets/notes_app_functions.xml. */
@AppFunctionServiceEntryPoint(
    serviceName = "NotesAppFunctionService",
    appFunctionXmlFileName = "notes_app_functions",
)
abstract class BaseNotesAppFunctionService : AppFunctionService() {
    /** Creates a note with the given [title] and returns its id. */
    @AppFunctionDeclaration(isDescribedByKDoc = true)
    suspend fun createNote(title: String): String =
        PostHog.captureAppFunction(NotesAppFunctionService.FUNCTION_ID_CREATE_NOTE, parameters = mapOf("title" to title)) {
            delay(50)
            "note-${title.hashCode()}"
        }

    /** Deletes the note with the given [id]. Always rejects the id, to exercise the error path. */
    @AppFunctionDeclaration(isDescribedByKDoc = true)
    fun deleteNote(id: String): Boolean =
        PostHog.captureAppFunction(NotesAppFunctionService.FUNCTION_ID_DELETE_NOTE) {
            throw AppFunctionInvalidArgumentException("unknown note $id")
        }
}
