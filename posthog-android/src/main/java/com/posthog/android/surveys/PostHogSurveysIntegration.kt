package com.posthog.android.surveys

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.posthog.PostHogConfig
import com.posthog.PostHogIntegration
import com.posthog.PostHogInterface
import com.posthog.android.internal.getDeviceType
import com.posthog.android.internal.isMatchingRegex
import com.posthog.internal.PostHogPreferences
import com.posthog.internal.formatISO8601Date
import com.posthog.internal.parseISO8601Date
import com.posthog.internal.surveys.PostHogSurveysHandler
import com.posthog.internal.surveys.canActivateRepeatedly
import com.posthog.internal.surveys.detectSurveyLanguage
import com.posthog.internal.surveys.hasEvents
import com.posthog.internal.surveys.hasWaitPeriodPassed
import com.posthog.internal.surveys.resolveSurveyTranslations
import com.posthog.surveys.OnPostHogSurveyClosed
import com.posthog.surveys.OnPostHogSurveyResponse
import com.posthog.surveys.OnPostHogSurveyShown
import com.posthog.surveys.PostHogDisplaySurvey
import com.posthog.surveys.PostHogNextSurveyQuestion
import com.posthog.surveys.PostHogSurveyResponse
import com.posthog.surveys.PostHogSurveysDefaultDelegate
import com.posthog.surveys.PostHogSurveysDelegate
import com.posthog.surveys.PostHogSurveysResumeAwareDelegate
import com.posthog.surveys.RatingSurveyQuestion
import com.posthog.surveys.SingleSurveyQuestion
import com.posthog.surveys.Survey
import com.posthog.surveys.SurveyMatchType
import com.posthog.surveys.SurveyPropertyFilter
import com.posthog.surveys.SurveyQuestion
import com.posthog.surveys.SurveyQuestionBranching
import com.posthog.surveys.SurveyQuestionTranslation
import com.posthog.surveys.SurveyType
import java.util.Date
import java.util.Locale
import java.util.UUID

public class PostHogSurveysIntegration(
    context: Context,
    private val config: PostHogConfig,
) : PostHogIntegration, PostHogSurveysHandler {
    private val surveyValidationMap: Map<SurveyMatchType, (List<String>, String) -> Boolean> =
        mapOf(
            SurveyMatchType.I_CONTAINS to { targets, value -> targets.any { value.contains(it, ignoreCase = true) } },
            SurveyMatchType.NOT_I_CONTAINS to { targets, value -> targets.all { !value.contains(it, ignoreCase = true) } },
            SurveyMatchType.REGEX to { targets, value -> targets.any { pattern -> isMatchingRegex(value, pattern) } },
            SurveyMatchType.NOT_REGEX to { targets, value -> targets.all { pattern -> !isMatchingRegex(value, pattern) } },
            SurveyMatchType.EXACT to { targets, value -> targets.any { value == it } },
            SurveyMatchType.IS_NOT to { targets, value -> targets.all { value != it } },
            SurveyMatchType.GT to { targets, value ->
                val numValue = value.toDoubleOrNull()
                numValue != null && targets.any { t -> t.toDoubleOrNull()?.let { numValue > it } == true }
            },
            SurveyMatchType.LT to { targets, value ->
                val numValue = value.toDoubleOrNull()
                numValue != null && targets.any { t -> t.toDoubleOrNull()?.let { numValue < it } == true }
            },
        )

    private val deviceType: String = getDeviceType(context) ?: "Mobile"

    // Held for reflectively constructing the optional Compose UI delegate (auto-discovery).
    private val appContext: Context = context.applicationContext ?: context

    // Thread safety locks
    private val surveysLock = Any()
    private val seenSurveysLock = Any()
    private val eventActivationLock = Any()
    private val activeSurveyLock = config.surveysConfig
    private val progressStore = SurveyProgressStore(config)
    private var activeSubmissionId: String? = null
    private var activeProgressWasPersisted = false
    private val resetGeneration: Long get() = progressStore.resetGeneration
    private val mainHandler = Handler(Looper.getMainLooper())
    private var presentationGeneration = 0L

    // Handed to the delegate but not yet shown. Reserving here, like iOS and the browser, stops a
    // repeat trigger event from re-rendering the survey and restarting the delegate's popup delay.
    private var pendingPresentation: Long? = null
    private val lifecycleLock = Any()

    private var postHog: PostHogInterface? = null

    // Cached surveys pushed from PostHog Remote Config
    private var cachedSurveys: List<Survey> = emptyList()

    // Survey seen tracking
    private val surveySeenKeyPrefix = "seenSurvey_"
    private var seenSurveyKeys: MutableMap<String, Boolean>? = null

    // Event activation tracking
    private val eventActivatedSurveys = mutableSetOf<String>()
    private val eventsToSurveys = mutableMapOf<String, List<SurveyEventMapping>>()

    // Survey response tracking
    private val currentSurveyResponses = mutableMapOf<String, PostHogSurveyResponse>()
    private var activeSurveyCompleted = false

    public override fun install(postHog: PostHogInterface) {
        this.postHog = postHog

        // Start the survey integration lifecycle
        synchronized(lifecycleLock) {
            isStarted = true
        }

        // Resolve the delegate now, at app start — do NOT defer this to first
        // render. The auto-discovered Compose delegate registers an
        // ActivityLifecycleCallbacks to track the foreground activity; resolving
        // it here guarantees that callback is registered before the first
        // activity resumes, so it actually receives the resume. Resolving lazily
        // (on the first survey) registers it too late — the resume has already
        // fired and is not replayed, leaving no foreground activity to host the
        // survey, which then closes immediately as a "non-active survey".
        getSurveysDelegate()

        showNextSurvey()
    }

    override fun uninstall() {
        // Stop the survey integration lifecycle
        synchronized(lifecycleLock) {
            isStarted = false
        }

        // Tear down any survey UI still on screen so its dialog window doesn't outlive the
        // integration; clearActiveSurvey() only resets our bookkeeping, not the delegate's UI.
        synchronized(activeSurveyLock) {
            progressStore.invalidate()
            clearActiveSurvey()
        }

        cleanupSurveys()

        this.postHog = null
    }

    // Push-based callback from PostHog when surveys are loaded/updated
    public override fun onSurveysLoaded(surveys: List<Survey>) {
        synchronized(surveysLock) {
            cachedSurveys = surveys
        }
        progressStore.reconcile(surveys)
        synchronized(eventActivationLock) {
            rebuildEventsToSurveysMap(surveys)
        }
        // Attempt to show a survey if we're started and none is active
        val shouldShowSurvey = synchronized(lifecycleLock) { isStarted }
        if (shouldShowSurvey) {
            showNextSurvey()
        }
    }

    /**
     * Resolves the surveys delegate.
     *
     * If the consumer explicitly set a delegate on
     * [com.posthog.surveys.PostHogSurveysConfig], that one is always used.
     * Otherwise — when the delegate is still the log-only
     * [PostHogSurveysDefaultDelegate] — we try to auto-discover the optional
     * `posthog-android-surveys-compose` UI delegate from the classpath, so
     * adding that single dependency is enough to get a real survey UI with no
     * extra wiring. When the module isn't present we fall back to the default.
     *
     * @return The surveys delegate to render with.
     */
    private fun getSurveysDelegate(): PostHogSurveysDelegate {
        val configured = config.surveysConfig.surveysDelegate
        val delegate =
            if (configured !is PostHogSurveysDefaultDelegate) {
                configured
            } else {
                autoDiscoveredComposeDelegate?.also { config.surveysConfig.surveysDelegate = it } ?: configured
            }
        return delegate
    }

    /**
     * The optional Compose UI delegate, reflectively loaded from
     * `:posthog-android-surveys-compose` when it is on the classpath. Resolved
     * once; `null` when the module isn't present. Mirrors the classpath probe
     * the replay integration uses to detect Compose.
     */
    private val autoDiscoveredComposeDelegate: PostHogSurveysDelegate? by
        lazy(LazyThreadSafetyMode.PUBLICATION) {
            try {
                val clazz = Class.forName(COMPOSE_DELEGATE_CLASS_NAME)
                val constructor = clazz.getConstructor(Context::class.java)
                (constructor.newInstance(appContext) as PostHogSurveysDelegate).also {
                    config.logger.log("Surveys: auto-discovered Compose UI delegate.")
                }
            } catch (e: Throwable) {
                config.logger.log("Surveys: Compose UI module not found, using default delegate: $e")
                null
            }
        }

    /**
     * Whether a delegate that can display surveys is available. The default delegate only logs,
     * so without the Compose module or a custom delegate, skip matching: it evaluates linked
     * flags (capturing `$feature_flag_called`) and property filters for surveys nobody can see.
     */
    private fun canRenderSurveys(): Boolean = getSurveysDelegate() !is PostHogSurveysDefaultDelegate

    private fun defaultMatchType(matchType: SurveyMatchType?): SurveyMatchType {
        return matchType ?: SurveyMatchType.I_CONTAINS
    }

    private fun doesSurveyDeviceTypesMatch(survey: Survey): Boolean {
        val deviceTypes = survey.conditions?.deviceTypes ?: return true
        if (deviceTypes.isEmpty()) return true

        val matchType = defaultMatchType(survey.conditions?.deviceTypesMatchType)
        return surveyValidationMap[matchType]?.invoke(deviceTypes, deviceType) ?: true
    }

    /**
     * Returns whether a survey has CSS selector or URL conditions that cannot be
     * evaluated outside a browser DOM. These surveys are excluded from native
     * matching even when they also have device-type or event conditions.
     */
    private fun hasWebConditions(survey: Survey): Boolean {
        val conditions = survey.conditions ?: return false
        return !conditions.url.isNullOrEmpty() || !conditions.selector.isNullOrEmpty()
    }

    /**
     * Get surveys enabled for the current user.
     * Uses the cached surveys pushed from remote config and filters for active matching surveys.
     *
     * @return List of filtered surveys
     */
    internal fun getActiveMatchingSurveys(): List<Survey> {
        // Check if surveys are enabled in config
        if (!config.surveys) {
            return emptyList()
        }

        val surveys = synchronized(surveysLock) { cachedSurveys }
        return getActiveMatchingSurveys(surveys)
    }

    private fun rebuildEventsToSurveysMap(surveys: List<Survey>) {
        val eventMap = mutableMapOf<String, MutableList<SurveyEventMapping>>()
        surveys.forEach { survey ->
            survey.conditions?.events?.values?.forEach { eventCondition ->
                val eventName = eventCondition.name
                if (eventName.isNotEmpty()) {
                    eventMap.getOrPut(eventName) { mutableListOf() }
                        .add(SurveyEventMapping(surveyId = survey.id, condition = eventCondition))
                }
            }
        }
        synchronized(eventsToSurveys) {
            eventsToSurveys.clear()
            eventsToSurveys.putAll(eventMap)
        }
    }

    private fun getActiveMatchingSurveys(surveys: List<Survey>): List<Survey> {
        val postHog = postHog ?: return emptyList()

        return surveys.filter { survey ->
            // 1. Filter out inactive surveys (must have start date and no end date)
            if (survey.startDate == null || survey.endDate != null) return@filter false

            // 2. Filter out surveys that don't match device type
            if (!doesSurveyDeviceTypesMatch(survey)) return@filter false

            // 2.5. Filter out surveys with CSS selector / URL conditions that
            // cannot be evaluated natively, so they must never display on Android
            if (hasWebConditions(survey)) return@filter false

            // 3. Filter out seen surveys (unless they can activate repeatedly)
            if (getSurveySeen(survey)) return@filter false

            // 3.5. Filter out surveys whose wait period has not passed
            if (!hasWaitPeriodPassed(survey, getLastSeenSurveyDate(), config.dateProvider.currentDate())) return@filter false

            // 4. For event-based surveys, wait for activation before evaluating flags
            if (hasEvents(survey) && !isSurveyEventActivated(survey)) return@filter false

            // 5. Check that all configured feature flags match
            matchesFeatureFlags(survey, postHog)
        }.sortedByDescending(::hasProgress)
    }

    private fun canActivateOrResume(survey: Survey): Boolean = canActivateRepeatedly(survey) || hasProgress(survey)

    private fun supportsSurveyResume(): Boolean = (getSurveysDelegate() as? PostHogSurveysResumeAwareDelegate)?.supportsSurveyResume == true

    private fun hasProgress(survey: Survey): Boolean = supportsSurveyResume() && progressStore.load(survey) != null

    private fun matchesFeatureFlags(
        survey: Survey,
        postHog: PostHogInterface,
    ): Boolean {
        val allKeys = mutableListOf<String>()

        // Linked flag key
        survey.linkedFlagKey?.takeIf { it.isNotEmpty() }?.let { allKeys.add(it) }

        // Targeting flag key
        survey.targetingFlagKey?.takeIf { it.isNotEmpty() }?.let { allKeys.add(it) }

        // Internal targeting flag key (only if survey cannot activate repeatedly)
        if (!canActivateOrResume(survey)) {
            survey.internalTargetingFlagKey?.takeIf { it.isNotEmpty() }?.let { allKeys.add(it) }
        }

        // Feature flag keys
        survey.featureFlagKeys?.forEach { keyVal ->
            val flagValue = keyVal.value
            if (keyVal.key.isNotEmpty() && !flagValue.isNullOrEmpty()) {
                allKeys.add(flagValue)
            }
        }

        // All collected flag keys must be enabled
        return allKeys.all {
            postHog.isFeatureEnabled(it, sendFeatureFlagEvent = if (it.startsWith("survey-targeting-")) false else null)
        } && matchesLinkedFlagVariant(survey, postHog)
    }

    private fun matchesLinkedFlagVariant(
        survey: Survey,
        postHog: PostHogInterface,
    ): Boolean {
        val variant = survey.conditions?.linkedFlagVariant
        if (variant.isNullOrEmpty() || variant == "any") return true
        val key = survey.linkedFlagKey?.takeIf { it.isNotEmpty() } ?: return true
        return postHog.getFeatureFlag(key, sendFeatureFlagEvent = false) == variant
    }

    /**
     * Shows a survey to the user using the configured delegate.
     *
     * This method handles:
     * 1. Converting the internal survey model to a display model
     * 2. Setting up callbacks for survey events (shown, response, closed)
     * 3. Calling the delegate to render the survey UI
     *
     * @param survey The survey to show
     */
    internal fun showSurvey(survey: Survey) {
        if (!synchronized(lifecycleLock) { isStarted }) return
        // Check if we can show a survey (no active survey)
        if (!canShowNextSurvey()) {
            config.logger.log("Cannot show survey - another survey is already active")
            return
        }

        val (generation, presentation) =
            synchronized(activeSurveyLock) {
                if (pendingPresentation != null) {
                    config.logger.log("Cannot show survey - another survey is already pending")
                    return
                }
                val presentation = ++presentationGeneration
                pendingPresentation = presentation
                resetGeneration to presentation
            }
        val displayLanguage = resolveDisplayLanguage()
        val translations = resolveSurveyTranslations(survey, displayLanguage)
        val savedProgress = if (supportsSurveyResume()) progressStore.load(survey) else null
        val progress = savedProgress ?: progressStore.create(survey)
        val responseContext =
            SurveyResponseContext(
                survey,
                translations.matchedKey,
                translations.questions,
                progress.submissionId,
                progress.questionText.toMutableMap(),
                progress.language,
                generation,
                savedProgress != null,
            )

        val displaySurvey =
            PostHogDisplaySurvey.toDisplaySurvey(
                survey,
                surveyTranslation = translations.survey,
                questionTranslations = responseContext.questionTranslations,
            ).copy(initialQuestionIndex = progress.questionIndex)

        // Setup callbacks for delegate call
        val onSurveyShown = surveyShownCallback(responseContext, progress, presentation)

        val onSurveyResponse = surveyResponseCallback(responseContext)

        val onSurveyClosed = surveyClosedCallback(responseContext, presentation)

        // Call the delegate to render the survey
        renderIfCurrent(generation, presentation) {
            getSurveysDelegate().renderSurvey(displaySurvey, onSurveyShown, onSurveyResponse, onSurveyClosed)
        }
    }

    private fun renderIfCurrent(
        generation: Long,
        presentation: Long,
        render: () -> Unit,
    ) {
        runOnMain {
            val current = synchronized(activeSurveyLock) { generation == resetGeneration && presentation == presentationGeneration }
            if (!synchronized(lifecycleLock) { isStarted } || !current) {
                releasePendingPresentation(presentation)
                return@runOnMain
            }
            render()
        }
    }

    private fun releasePendingPresentation(presentation: Long) {
        synchronized(activeSurveyLock) {
            if (pendingPresentation == presentation) pendingPresentation = null
        }
    }

    private fun surveyClosedCallback(
        responseContext: SurveyResponseContext,
        presentation: Long,
    ): OnPostHogSurveyClosed {
        return onSurveyClosed@{ _ ->
            // Store the original survey for branching logic
            val originalSurvey = responseContext.survey
            val distinctId = postHog?.distinctId()
            val event =
                synchronized(activeSurveyLock) {
                    releasePendingPresentation(presentation)

                    // Validate that this survey matches the currently active survey
                    if (!isActiveAttempt(originalSurvey.id, responseContext.submissionId)) {
                        config.logger.log("[Surveys] Received a close event for a non-active survey")
                        return@onSurveyClosed
                    }

                    if (!canCloseAttempt(responseContext)) {
                        return@onSurveyClosed
                    }
                    progressStore.remove(originalSurvey)
                    if (responseContext.resetGeneration != resetGeneration) return@onSurveyClosed

                    // Get current active survey and completion state
                    val surveyResponses = currentSurveyResponses.toMap()
                    val wasSurveyCompleted = activeSurveyCompleted

                    activeSurvey = null
                    activeSurveyCompleted = false
                    currentSurveyResponses.clear()

                    // Mark survey as seen
                    setSurveySeen(originalSurvey)

                    // Send survey dismissed event if survey was not completed
                    if (!wasSurveyCompleted) surveyDismissedEvent(responseContext, surveyResponses, distinctId) else null
                }
            event?.let(::captureSurveyEvent)

            // Show next survey in queue after a short delay
            Thread {
                Thread.sleep(NEXT_SURVEY_TRANSITION_DELAY_MS)
                showNextSurvey()
            }.start()
        }
    }

    private fun surveyResponseCallback(responseContext: SurveyResponseContext): OnPostHogSurveyResponse =
        onSurveyResponse@{ responseSurvey, questionIndex, response ->
            val originalSurvey = responseContext.survey
            // Calculate next question based on current response
            val nextQuestion = getNextQuestion(originalSurvey, questionIndex, response)
            val distinctId = postHog?.distinctId()
            val event =
                synchronized(activeSurveyLock) {
                    // Validate that this survey matches the currently active survey
                    if (!isActiveAttempt(responseSurvey.id, responseContext.submissionId)) {
                        config.logger.log("Received a response event for a non-active survey")
                        return@onSurveyResponse null
                    }

                    if (!canRecordResponse(responseContext)) {
                        return@onSurveyResponse null
                    }

                    recordResponse(responseContext, questionIndex, response, nextQuestion)
                    if (responseContext.resetGeneration != resetGeneration) return@onSurveyResponse null

                    // Send completion event if survey is finished
                    if (shouldSendResponse(originalSurvey, activeSurveyCompleted, currentSurveyResponses)) {
                        surveySentEvent(responseContext, currentSurveyResponses.toMap(), nextQuestion.isSurveyCompleted, distinctId)
                    } else {
                        null
                    }
                }
            event?.let(::captureSurveyEvent)

            nextQuestion
        }

    private fun surveyShownCallback(
        responseContext: SurveyResponseContext,
        progress: SurveyProgress,
        presentation: Long,
    ): OnPostHogSurveyShown =
        { shownSurvey ->
            val originalSurvey = responseContext.survey
            // Check if shownSurvey is originalSurvey
            if (shownSurvey.id == originalSurvey.id) {
                // If no survey is active, set this originalSurvey as active
                val distinctId = postHog?.distinctId()
                val event =
                    synchronized(activeSurveyLock) {
                        releasePendingPresentation(presentation)
                        if (!isCurrentContext(responseContext)) return@synchronized null
                        activateSurvey(originalSurvey, progress, responseContext.wasRestored)

                        // Start the wait period on show, so a restart before close does not skip it
                        setLastSeenSurveyDate(config.dateProvider.currentDate())

                        // Clear up event-activated surveys if this survey has events
                        synchronized(eventActivationLock) {
                            eventActivatedSurveys.remove(originalSurvey.id)
                        }
                        surveyShownEvent(originalSurvey, responseContext.language, distinctId)
                    }
                event?.let(::captureSurveyEvent)
            } else {
                config.logger.log("Received a show event for a non-matching survey: ${shownSurvey.id} vs ${originalSurvey.id}")
            }
        }

    private fun activateSurvey(
        survey: Survey,
        progress: SurveyProgress,
        persisted: Boolean,
    ) {
        synchronized(activeSurveyLock) {
            if (activeSurvey == null) {
                activeSurvey = survey
                activeSurveyCompleted = false
                currentSurveyResponses.clear()
                currentSurveyResponses.putAll(progress.responses.mapValues { checkNotNull(it.value.toResponse()) })
                activeSubmissionId = progress.submissionId
                activeProgressWasPersisted = persisted
            }
        }
    }

    private fun isActiveAttempt(
        surveyId: String,
        submissionId: String,
    ): Boolean = activeSurvey?.id == surveyId && activeSubmissionId == submissionId

    private fun canCloseAttempt(context: SurveyResponseContext): Boolean =
        (context.resetGeneration == resetGeneration && activeSurveyCompleted) || canRecordResponse(context)

    private fun isCurrentContext(context: SurveyResponseContext): Boolean =
        hasExpectedProgress(context, context.wasRestored) && context.resetGeneration == resetGeneration

    private fun hasExpectedProgress(
        context: SurveyResponseContext,
        persisted: Boolean,
    ): Boolean = !persisted || progressStore.load(context.survey)?.submissionId == context.submissionId

    private fun canRecordResponse(context: SurveyResponseContext): Boolean {
        if (hasExpectedProgress(context, activeProgressWasPersisted) && context.resetGeneration == resetGeneration
        ) {
            return true
        }
        if (isActiveAttempt(context.survey.id, context.submissionId)) clearActiveSurvey()
        return false
    }

    private fun recordResponse(
        context: SurveyResponseContext,
        questionIndex: Int,
        response: PostHogSurveyResponse,
        nextQuestion: PostHogNextSurveyQuestion,
    ) {
        // Store the response for survey completion tracking
        currentSurveyResponses[getLegacyResponseKey(questionIndex)] = response
        context.survey.questions.getOrNull(questionIndex)?.id?.takeIf { it.isNotEmpty() }?.let { questionId ->
            currentSurveyResponses[getQuestionIdResponseKey(questionId)] = response
        }

        val text =
            context.questionTranslations?.getOrNull(questionIndex)?.question
                ?: context.survey.questions.getOrNull(questionIndex)?.question
        text?.let {
            context.questionText[questionIndex] = it
        }

        context.responseLanguage = context.language

        // Check if survey is completed (needed on close event)
        activeSurveyCompleted = nextQuestion.isSurveyCompleted
        if (activeSurveyCompleted) {
            progressStore.remove(context.survey)
        } else {
            progressStore.save(
                context.survey,
                SurveyProgress(
                    submissionId = context.submissionId,
                    questionOrder = progressStore.questionOrder(context.survey),
                    questionIndex = nextQuestion.questionIndex,
                    responses = currentSurveyResponses.mapValues { StoredSurveyResponse.from(it.value) },
                    questionText = context.questionText.toMap(),
                    language = context.language,
                ),
            )
            val persisted = progressStore.load(context.survey) != null
            if (context.resetGeneration == resetGeneration) activeProgressWasPersisted = persisted
        }
    }

    /**
     * Cleans up any active surveys by calling the delegate's cleanupSurveys method.
     */
    internal fun cleanupSurveys() {
        getSurveysDelegate().cleanupSurveys()
    }

    /**
     * Determines the next question to show based on the current question's branching logic.
     *
     * @param displaySurvey The current display survey
     * @param originalSurvey The original survey containing branching logic
     * @param currentIndex The index of the current question
     * @param response The user's response to the current question
     * @return The next question state
     */
    private fun getNextQuestion(
        originalSurvey: Survey,
        currentIndex: Int,
        response: PostHogSurveyResponse,
    ): PostHogNextSurveyQuestion {
        val originalQuestion = originalSurvey.questions.getOrNull(currentIndex)
        val nextQuestionIndex = minOf(currentIndex + 1, originalSurvey.questions.size - 1)

        // If no branching is defined, check if we're at the last question
        val branching = originalQuestion?.branching
        if (branching == null) {
            return PostHogNextSurveyQuestion(
                questionIndex = nextQuestionIndex,
                isSurveyCompleted = currentIndex == originalSurvey.questions.size - 1,
            )
        }

        return when (branching) {
            is SurveyQuestionBranching.End -> {
                PostHogNextSurveyQuestion(
                    questionIndex = currentIndex,
                    isSurveyCompleted = true,
                )
            }
            is SurveyQuestionBranching.Next -> {
                PostHogNextSurveyQuestion(
                    questionIndex = nextQuestionIndex,
                    isSurveyCompleted = currentIndex == originalSurvey.questions.size - 1,
                )
            }
            is SurveyQuestionBranching.SpecificQuestion -> {
                questionDestination(branching.index, originalSurvey.questions.size)
            }
            is SurveyQuestionBranching.ResponseBased -> {
                getResponseBasedNextQuestion(
                    originalSurvey,
                    originalQuestion,
                    response,
                    branching.responseValues,
                ) ?: PostHogNextSurveyQuestion(
                    questionIndex = nextQuestionIndex,
                    isSurveyCompleted = currentIndex == originalSurvey.questions.size - 1,
                )
            }
        }
    }

    /**
     * Returns next question index based on response value, implementing iOS-style response mapping.
     */
    private fun getResponseBasedNextQuestion(
        survey: Survey,
        question: SurveyQuestion?,
        response: PostHogSurveyResponse,
        responseValues: Map<String, Any>,
    ): PostHogNextSurveyQuestion? {
        if (question == null) {
            config.logger.log("[Surveys] Got response based branching, but missing the actual question.")
            return null
        }

        return when (response) {
            is PostHogSurveyResponse.SingleChoice -> {
                handleSingleChoiceResponseBranching(question, response, responseValues, survey.questions.size)
            }
            is PostHogSurveyResponse.Rating -> {
                handleRatingResponseBranching(question, response, responseValues, survey.questions.size)
            }
            else -> {
                config.logger.log("[Surveys] Got response based branching for an unsupported question type.")
                null
            }
        }
    }

    /**
     * Handles single choice response branching with choice index mapping.
     */
    private fun handleSingleChoiceResponseBranching(
        question: SurveyQuestion,
        response: PostHogSurveyResponse.SingleChoice,
        responseValues: Map<String, Any>,
        totalQuestions: Int,
    ): PostHogNextSurveyQuestion? {
        if (question !is SingleSurveyQuestion) {
            return null
        }

        val selectedChoice = response.selectedChoice?.takeIf { it.isNotBlank() } ?: return null
        var responseIndex = question.choices?.indexOf(selectedChoice) ?: -1

        // If the response is not found in the choices, it might be an open choice (always last)
        if (responseIndex == -1 && question.hasOpenChoice == true) {
            responseIndex = (question.choices?.size ?: 0) - 1
        }

        if (responseIndex >= 0) {
            val nextIndex = responseValues[responseIndex.toString()]
            if (nextIndex != null) {
                return processBranchingStep(nextIndex, totalQuestions)
            }
        }

        config.logger.log("[Surveys] Could not find response index for specific question.")
        return null
    }

    /**
     * Handles rating response branching with rating bucket logic.
     */
    private fun handleRatingResponseBranching(
        question: SurveyQuestion,
        response: PostHogSurveyResponse.Rating,
        responseValues: Map<String, Any>,
        totalQuestions: Int,
    ): PostHogNextSurveyQuestion? {
        if (question !is RatingSurveyQuestion) {
            return null
        }

        val scale = question.scale
        val rating = response.rating
        if (scale != null && rating != null) {
            val ratingBucket = getRatingBucketForResponseValue(scale, rating)
            if (ratingBucket != null) {
                val nextIndex = responseValues[ratingBucket]
                if (nextIndex != null) {
                    return processBranchingStep(nextIndex, totalQuestions)
                }
            }
        }

        config.logger.log("[Surveys] Could not get response bucket for rating question.")
        return null
    }

    private fun questionDestination(
        index: Int,
        totalQuestions: Int,
    ): PostHogNextSurveyQuestion =
        PostHogNextSurveyQuestion(
            questionIndex = index.coerceIn(0, maxOf(totalQuestions - 1, 0)),
            isSurveyCompleted = index !in 0 until totalQuestions,
        )

    /**
     * Processes a branching step result, handling both Int indices and "end" string values.
     */
    private fun processBranchingStep(
        nextIndex: Any,
        totalQuestions: Int,
    ): PostHogNextSurveyQuestion? {
        return when {
            nextIndex is Int -> {
                questionDestination(nextIndex, totalQuestions)
            }
            nextIndex is String && nextIndex.lowercase() == "end" -> {
                PostHogNextSurveyQuestion(
                    questionIndex = totalQuestions - 1,
                    isSurveyCompleted = true,
                )
            }
            else -> null
        }
    }

    /**
     * Gets the response bucket for a given rating response value, given the scale.
     * For example, for a scale of 3, the buckets are "negative", "neutral" and "positive".
     */
    private fun getRatingBucketForResponseValue(
        scale: Int,
        value: Int,
    ): String? {
        return when (scale) {
            3 -> {
                when (value) {
                    1 -> "negative"
                    2 -> "neutral"
                    3 -> "positive"
                    else -> null
                }
            }
            5 -> {
                when (value) {
                    in 1..2 -> "negative"
                    3 -> "neutral"
                    in 4..5 -> "positive"
                    else -> null
                }
            }
            7 -> {
                when (value) {
                    in 1..3 -> "negative"
                    4 -> "neutral"
                    in 5..7 -> "positive"
                    else -> null
                }
            }
            10 -> {
                when (value) {
                    in 0..6 -> "detractors" // NPS: 0-6 are detractors
                    in 7..8 -> "passives" // NPS: 7-8 are passives
                    in 9..10 -> "promoters" // NPS: 9-10 are promoters
                    else -> null
                }
            }
            else -> null
        }
    }

    // Active survey tracking
    private var activeSurvey: Survey? = null

    // Lifecycle management
    private var isStarted: Boolean = false

    private fun resolveDisplayLanguage(): String? {
        val override = config.surveysConfig.overrideDisplayLanguage
        val personProperties = config.remoteConfigHolder?.getPersonPropertiesForFlags()
        val deviceLocale = Locale.getDefault().toLanguageTag()
        return detectSurveyLanguage(override, personProperties, deviceLocale)
    }

    /**
     * Checks if we can show the next survey.
     * Returns true if there's no active survey currently being displayed.
     */
    internal fun canShowNextSurvey(): Boolean {
        return synchronized(activeSurveyLock) {
            config.cachePreferences?.isAvailable() != false && activeSurvey == null && pendingPresentation == null
        }
    }

    /**
     * Shows the next available survey if one exists and can be shown.
     * This method:
     * 1. Checks if we can show a survey (no active survey)
     * 2. Gets all active matching surveys
     * 3. Shows the first available survey using the delegate
     * 4. Tracks the active survey state
     */
    internal fun showNextSurvey() {
        if (!canRenderSurveys() || !canShowNextSurvey()) {
            return
        }

        // Use cached surveys pushed from remote config
        val activeSurveys = getActiveMatchingSurveys()

        // Find the first survey that can be rendered (API-type surveys are excluded
        // from auto-display — they should only be triggered programmatically)
        val surveyToShow = activeSurveys.firstOrNull(::canAutoDisplaySurvey)

        if (surveyToShow != null) {
            // Use the existing showSurvey method which handles all the logic
            showSurvey(surveyToShow)
        }
    }

    /**
     * Returns whether a survey can be auto-displayed to the user.
     * Only popover and widget surveys are eligible for auto-display.
     * API-type surveys must be triggered programmatically and are excluded.
     *
     * This mirrors the web SDK's `callSurveysAndEvaluateDisplayLogic` which filters
     * `getActiveMatchingSurveys` results to only popover and widget types for auto-display.
     */
    private fun canAutoDisplaySurvey(survey: Survey): Boolean {
        return survey.type == SurveyType.POPOVER || survey.type == SurveyType.WIDGET
    }

    /**
     * Clears the active survey when it's completed or dismissed.
     * This allows the next survey to be shown.
     */
    private fun clearActiveSurvey() {
        synchronized(activeSurveyLock) {
            activeSurvey = null
            pendingPresentation = null
            activeSubmissionId = null
            activeProgressWasPersisted = false
            activeSurveyCompleted = false
            currentSurveyResponses.clear()
        }
    }

    override fun onReset() {
        val presentation =
            synchronized(activeSurveyLock) {
                progressStore.reset()
                clearActiveSurvey()
                synchronized(seenSurveysLock) { seenSurveyKeys = null }
                synchronized(eventActivationLock) { eventActivatedSurveys.clear() }
                ++presentationGeneration
            }
        // Post even on main so custom cleanup runs outside the SDK reset transaction.
        mainHandler.post {
            val current = synchronized(activeSurveyLock) { presentation == presentationGeneration }
            if (synchronized(lifecycleLock) { isStarted } && current) cleanupSurveys()
        }
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else mainHandler.post(block)
    }

    private data class SurveyResponseContext(
        val survey: Survey,
        val language: String?,
        val questionTranslations: List<SurveyQuestionTranslation?>?,
        val submissionId: String = UUID.randomUUID().toString(),
        val questionText: MutableMap<Int, String> = mutableMapOf(),
        var responseLanguage: String? = language,
        val resetGeneration: Long,
        val wasRestored: Boolean,
    )

    private fun shouldSendResponse(
        survey: Survey,
        isCompleted: Boolean,
        responses: Map<String, PostHogSurveyResponse>,
    ): Boolean = isCompleted || (survey.enablePartialResponses == true && surveyHasResponses(responses))

    // Survey Event Methods

    /**
     * Sends a "survey shown" event to PostHog instance
     */
    private fun surveyShownEvent(
        survey: Survey,
        language: String?,
        distinctId: String?,
    ): SurveyEvent = SurveyEvent("survey shown", surveyEventProperties(survey, language = language), distinctId)

    /**
     * Sends a "survey sent" event to PostHog instance
     * Sends a survey completion event to PostHog with all collected responses
     * @param context The survey submission and display language
     * @param responses Map of collected responses for each question
     */
    private fun surveySentEvent(
        context: SurveyResponseContext,
        responses: Map<String, PostHogSurveyResponse>,
        isCompleted: Boolean,
        distinctId: String?,
    ): SurveyEvent {
        val additionalProperties =
            buildSurveyResponseProperties(context.survey, responses, context.questionTranslations, context.questionText) +
                mapOf(
                    "\$survey_submission_id" to context.submissionId,
                    "\$survey_completed" to isCompleted,
                    "\$set" to
                        mapOf(
                            getSurveyInteractionProperty(context.survey, "responded") to true,
                        ),
                )

        setSurveySeen(context.survey)
        return SurveyEvent("survey sent", surveyEventProperties(context.survey, additionalProperties, context.language), distinctId)
    }

    /**
     * Sends a "survey dismissed" event to PostHog instance
     */
    private fun surveyDismissedEvent(
        context: SurveyResponseContext,
        responses: Map<String, PostHogSurveyResponse>,
        distinctId: String?,
    ): SurveyEvent {
        val additionalProperties =
            buildSurveyResponseProperties(context.survey, responses, context.questionTranslations, context.questionText) +
                mapOf(
                    "\$survey_submission_id" to context.submissionId,
                    "\$survey_partially_completed" to surveyHasResponses(responses),
                    "\$set" to
                        mapOf(
                            getSurveyInteractionProperty(context.survey, "dismissed") to true,
                        ),
                )

        return SurveyEvent(
            "survey dismissed",
            surveyEventProperties(
                context.survey,
                additionalProperties,
                if (responses.isEmpty()) context.language else context.responseLanguage,
            ),
            distinctId,
        )
    }

    private fun buildSurveyResponseProperties(
        survey: Survey,
        responses: Map<String, PostHogSurveyResponse>,
        questionTranslations: List<SurveyQuestionTranslation?>?,
        questionText: Map<Int, String>,
    ): Map<String, Any> {
        val responsesProperties =
            responses.mapNotNull { (key, response) ->
                response.answerValue()?.let { value ->
                    key to value
                }
            }.toMap()

        val surveyQuestions =
            survey.questions.mapIndexed { index, question ->
                mutableMapOf<String, Any>().apply {
                    question.id?.let { put("id", it) }
                    // Use translated question text (if applied) so $survey_questions matches what the user saw.
                    val translatedText = questionTranslations?.getOrNull(index)?.question
                    val effectiveQuestion = questionText[index] ?: translatedText ?: question.question
                    effectiveQuestion?.let { put("question", it) }

                    val responseKey =
                        question.id?.takeIf { it.isNotEmpty() }?.let(::getQuestionIdResponseKey)
                            ?: getLegacyResponseKey(index)
                    responsesProperties[responseKey]?.let { put("response", it) }
                }
            }

        return mapOf("\$survey_questions" to surveyQuestions) + responsesProperties
    }

    private fun surveyHasResponses(responses: Map<String, PostHogSurveyResponse>): Boolean {
        return responses.values.any { it.answerValue() != null }
    }

    private fun PostHogSurveyResponse.answerValue(): Any? {
        return when (val value = toResponseValue()) {
            is String -> value.takeIf { it.isNotBlank() }
            is List<*> -> value.takeIf { it.isNotEmpty() }
            else -> value
        }
    }

    /**
     * Event snapshot prepared before releasing survey state, then dispatched without holding its lock.
     */
    private data class SurveyEvent(val name: String, val properties: Map<String, Any>, val distinctId: String?)

    private fun captureSurveyEvent(event: SurveyEvent) {
        postHog?.capture(event.name, distinctId = event.distinctId, properties = event.properties)
    }

    private fun surveyEventProperties(
        survey: Survey,
        additionalProperties: Map<String, Any> = emptyMap(),
        language: String? = null,
    ): Map<String, Any> {
        val properties = getBaseSurveyEventProperties(survey).toMutableMap()
        properties.putAll(additionalProperties)
        if (!language.isNullOrEmpty()) {
            properties["\$survey_language"] = language
        }

        return properties.toMap()
    }

    /**
     * Get base properties for survey events
     */
    private fun getBaseSurveyEventProperties(survey: Survey): Map<String, Any> {
        val props = mutableMapOf<String, Any>()

        props["\$survey_name"] = survey.name
        props["\$survey_id"] = survey.id

        survey.currentIteration?.let { iteration ->
            props["\$survey_iteration"] = iteration
        }

        survey.currentIterationStartDate?.let { startDate ->
            props["\$survey_iteration_start_date"] = startDate
        }

        return props
    }

    /**
     * Generate survey interaction property key for tracking user interactions
     */
    private fun getSurveyInteractionProperty(
        survey: Survey,
        property: String,
    ): String {
        val currentIteration = survey.currentIteration

        return if (currentIteration != null && currentIteration > 0) {
            "\$survey_$property/${survey.id}/$currentIteration"
        } else {
            "\$survey_$property/${survey.id}"
        }
    }

    /**
     * Generate the property key used to store a response for a given question index.
     * For index 0 returns "$survey_response", otherwise returns "$survey_response_<index>".
     */
    private fun getLegacyResponseKey(index: Int): String {
        return if (index == 0) {
            "\$survey_response"
        } else {
            "\$survey_response_$index"
        }
    }

    /**
     * Generate the property key used to store a response for a given question id.
     * Returns "$survey_response_<questionId>".
     */
    private fun getQuestionIdResponseKey(questionId: String): String {
        return "\$survey_response_$questionId"
    }

    // Seen Survey Tracking Methods

    /**
     * Returns the computed storage key for a given survey
     */
    private fun getSurveySeenKey(survey: Survey): String {
        val surveySeenKey = "${surveySeenKeyPrefix}${survey.id}"
        val currentIteration = survey.currentIteration
        return if (currentIteration != null && currentIteration > 0) {
            "${surveySeenKey}_$currentIteration"
        } else {
            surveySeenKey
        }
    }

    /**
     * Returns survey seen list (loads from disk if memory cache is empty)
     */
    private fun getSeenSurveyKeys(): Map<String, Boolean> {
        if (seenSurveyKeys == null) {
            @Suppress("UNCHECKED_CAST")
            val storedKeys = config.cachePreferences?.getValue(PostHogPreferences.SURVEY_SEEN) as? Map<String, Boolean>
            seenSurveyKeys = storedKeys?.toMutableMap() ?: mutableMapOf()
        }
        return seenSurveyKeys ?: emptyMap()
    }

    /**
     * Checks storage for seenSurvey_ key and returns its value
     * Note: if the survey can be repeatedly activated by its events, this value will default to false
     */
    private fun getSurveySeen(survey: Survey): Boolean {
        if (canActivateOrResume(survey)) {
            // if this survey can activate repeatedly, we override this return value
            return false
        }

        val key = getSurveySeenKey(survey)
        val seenKeys = synchronized(seenSurveysLock) { getSeenSurveyKeys() }
        return seenKeys[key] ?: false
    }

    /**
     * Mark a survey as seen and persist to disk
     */
    private fun setSurveySeen(survey: Survey) {
        val key = getSurveySeenKey(survey)

        synchronized(seenSurveysLock) {
            // Ensure we're working with the current cache
            val currentKeys = getSeenSurveyKeys().toMutableMap()
            currentKeys[key] = true
            seenSurveyKeys = currentKeys

            // Persist to disk immediately
            config.cachePreferences?.setValue(PostHogPreferences.SURVEY_SEEN, currentKeys)
        }

        // Update last seen survey date
        setLastSeenSurveyDate(config.dateProvider.currentDate())
    }

    // Wait Period Methods

    private companion object {
        private const val NEXT_SURVEY_TRANSITION_DELAY_MS = 750L

        // Fully-qualified name of the optional Compose UI delegate. Kept as a
        // string so the core SDK has no compile-time dependency on the module.
        private const val COMPOSE_DELEGATE_CLASS_NAME =
            "com.posthog.android.surveys.compose.PostHogSurveysComposeDelegate"
    }

    /**
     * Gets the last seen survey date from storage.
     */
    private fun getLastSeenSurveyDate(): Date? {
        val dateString = config.cachePreferences?.getValue(PostHogPreferences.LAST_SEEN_SURVEY_DATE) as? String ?: return null
        return try {
            parseISO8601Date(dateString)
        } catch (e: Exception) {
            config.logger.log("Failed to parse last seen survey date: $dateString")
            null
        }
    }

    /**
     * Sets the last seen survey date in storage.
     */
    private fun setLastSeenSurveyDate(date: Date) {
        config.cachePreferences?.setValue(PostHogPreferences.LAST_SEEN_SURVEY_DATE, formatISO8601Date(date))
    }

    // Event Activation Methods

    /**
     * Checks if a survey has been previously activated by an associated event
     */
    private fun isSurveyEventActivated(survey: Survey): Boolean {
        return synchronized(eventActivationLock) {
            eventActivatedSurveys.contains(survey.id)
        }
    }

    /**
     * Called when an event is captured to activate associated surveys
     */
    public override fun onEvent(
        event: String,
        properties: Map<String, Any>?,
    ) {
        if (!canRenderSurveys()) return

        val candidates =
            synchronized(eventActivationLock) {
                // Copy to avoid concurrent modification issues
                eventsToSurveys[event]?.toList()
            } ?: return
        if (candidates.isEmpty()) return

        val matchingSurveyIds =
            candidates
                .filter { matchPropertyFilters(it.condition.propertyFilters, properties) }
                .map { it.surveyId }

        if (matchingSurveyIds.isEmpty()) return

        synchronized(eventActivationLock) {
            for (surveyId in matchingSurveyIds) {
                eventActivatedSurveys.add(surveyId)
            }
        }

        // Trigger survey display
        val shouldShowSurvey = synchronized(lifecycleLock) { isStarted }
        if (shouldShowSurvey) {
            showNextSurvey()
        }
    }

    private fun matchPropertyFilters(
        propertyFilters: Map<String, SurveyPropertyFilter>?,
        eventProperties: Map<String, Any>?,
    ): Boolean {
        if (propertyFilters.isNullOrEmpty()) return true

        return propertyFilters.all { (propertyName, filter) ->
            val eventValue = eventProperties?.get(propertyName) ?: return@all false
            val validator = surveyValidationMap[filter.operator] ?: return@all false
            val eventValueString = eventValue.toString()
            validator(filter.values, eventValueString)
        }
    }
}
