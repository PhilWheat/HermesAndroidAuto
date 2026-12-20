package com.wheat.hermesauto.car

import androidx.car.app.CarContext
import androidx.car.app.CarToast
import androidx.car.app.annotations.RequiresCarApi
import androidx.car.app.messaging.model.CarMessage
import androidx.car.app.messaging.model.ConversationCallback
import androidx.car.app.messaging.model.ConversationItem
import androidx.car.app.model.Action
import androidx.car.app.model.CarIcon
import androidx.car.app.model.CarText
import androidx.car.app.model.Header
import androidx.car.app.model.ItemList
import androidx.car.app.model.ListTemplate
import androidx.car.app.model.MessageTemplate
import androidx.car.app.model.Template
import androidx.core.app.Person
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import com.wheat.hermesauto.hermes.ChatMessage
import com.wheat.hermesauto.hermes.MessageRole

/** The head-unit sessions list: five Hermes conversations with voice reply. */
@RequiresCarApi(7)
class SessionsScreen(
    private val carContext: CarContext,
    private val runtime: CarRuntime,
) : androidx.car.app.Screen(carContext) {

    private val selfPerson: Person = Person.Builder().setName("Me").setKey("self").build()
    private val hermesPerson: Person = Person.Builder().setName("Hermes").setKey("hermes").build()

    init {
        // Refresh sessions (unread state, new activity) when the list comes back.
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onResume(owner: LifecycleOwner) {
                runtime.refresh()
            }
        })
    }

    override fun onGetTemplate(): Template {
        return when (val state = runtime.currentState()) {
            is CarUiState.Loading -> ListTemplate.Builder()
                .setHeader(header())
                .setLoading(true)
                .build()

            is CarUiState.Error -> MessageTemplate.Builder(state.message)
                .setHeader(header())
                .build()

            is CarUiState.Ready ->
                if (state.rows.isEmpty()) {
                    // Content-less templates are rejected by hosts; say why instead.
                    MessageTemplate.Builder(
                        "No Hermes conversations yet for this profile. " +
                            "Check the profile in the app on your phone.",
                    )
                        .setHeader(header(withCompose = true))
                        .build()
                } else {
                    buildSessionsTemplate(state)
                }
        }
    }

    private fun header(withCompose: Boolean = false): Header {
        val builder = Header.Builder()
            .setStartHeaderAction(Action.APP_ICON)
            .setTitle("Hermes")
        if (withCompose) {
            builder.addEndHeaderAction(composeAction())
        }
        return builder.build()
    }

    /** The + action: creates a new conversation, oldest row rolls off. */
    private fun composeAction(): Action = Action.Builder()
        .setIcon(CarIcon.COMPOSE_MESSAGE)
        .setOnClickListener {
            runtime.createSession(
                onFailed = {
                    CarToast.makeText(
                        carContext,
                        "Could not start a new conversation — try again.",
                        CarToast.LENGTH_SHORT,
                    ).show()
                },
            )
        }
        .build()

    private fun buildSessionsTemplate(state: CarUiState.Ready): Template {
        if (carContext.carAppApiLevel >= CAR_API_MESSAGING) {
            // Modern receivers: templated messaging conversations.
            val listBuilder = ItemList.Builder()
            state.rows.forEach { row ->
                listBuilder.addItem(buildConversation(row))
            }
            return ListTemplate.Builder()
                .setHeader(header(withCompose = true))
                .setSingleList(listBuilder.build())
                .build()
        }

        // Old receivers (Car API < 7): plain rows, tap for the transcript.
        // Voice replies on these flow through the car's Messages app.
        val listBuilder = ItemList.Builder()
        state.rows.forEach { row ->
            listBuilder.addItem(
                androidx.car.app.model.Row.Builder()
                    .setTitle(row.summary.title)
                    .addText(row.summary.preview ?: "No preview")
                    .setOnClickListener {
                        screenManager.push(ConversationDetailScreen(carContext, row))
                    }
                    .build(),
            )
        }
        return ListTemplate.Builder()
            .setHeader(header(withCompose = true))
            .setSingleList(listBuilder.build())
            .build()
    }

    private companion object {
        const val MAX_MESSAGES = 3
        const val CAR_API_MESSAGING = 7
    }

    private fun buildConversation(row: SessionRow): ConversationItem {
        val base = row.messages.takeLast(MAX_MESSAGES).map { it.toCarMessage() }
        val visible = when {
            row.working -> base + workingMessage()
            base.isEmpty() -> listOf(placeholderMessage(row.summary.preview))
            else -> base
        }
        return ConversationItem.Builder(
            row.summary.id,
            CarText.create(row.summary.title),
            selfPerson,
            visible,
            ReplyDelegate(row.summary.id),
        ).build()
    }

    /** A conversation with no recent rows still needs one renderable message. */
    /**
     * A conversation with no rows still needs one renderable message. For a
     * brand-new conversation it is an unread starter, so the host treats the
     * conversation like one that just received a message and offers Reply
     * directly, instead of the "nothing to reply to" prompt.
     */
    private fun placeholderMessage(preview: String?): CarMessage = CarMessage.Builder()
        .setSender(hermesPerson)
        .setBody(CarText.create(preview?.takeIf { it.isNotBlank() } ?: "Say anything to start this conversation."))
        .setReceivedTimeEpochMillis(System.currentTimeMillis())
        .setRead(false)
        .build()

    private fun ChatMessage.toCarMessage(): CarMessage = CarMessage.Builder()
        .setSender(if (role == MessageRole.USER) selfPerson else hermesPerson)
        .setBody(CarText.create(body))
        .setReceivedTimeEpochMillis(receivedAtMs)
        .setRead(isRead)
        .build()

    private fun workingMessage(): CarMessage = CarMessage.Builder()
        .setSender(hermesPerson)
        .setBody(CarText.create("Hermes is working…"))
        .setReceivedTimeEpochMillis(System.currentTimeMillis())
        .setRead(true)
        .build()

    /** Host -> client callbacks: voice reply and mark-read for one session. */
    private inner class ReplyDelegate(private val sessionId: String) : ConversationCallback {

        override fun onMarkAsRead() {
            runtime.markRead(sessionId)
        }

        override fun onTextReply(replyText: String) {
            runtime.submit(sessionId, replyText)
            CarToast.makeText(carContext, "Hermes is working…", CarToast.LENGTH_SHORT).show()
        }
    }
}
