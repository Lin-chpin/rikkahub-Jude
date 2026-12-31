package me.rerere.rikkahub.di

import com.google.firebase.Firebase
import com.google.firebase.analytics.analytics
import com.google.firebase.crashlytics.crashlytics
import com.google.firebase.remoteconfig.remoteConfig
import kotlinx.serialization.json.Json
import me.rerere.highlight.Highlighter
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.ai.AILoggingManager
import me.rerere.rikkahub.data.ai.ImageGenerationService
import me.rerere.rikkahub.data.ai.tools.LocalTools
import me.rerere.rikkahub.data.ai.tools.ChatToolFactory
import me.rerere.rikkahub.data.datastore.ImageReferenceStore
import me.rerere.rikkahub.data.event.AppEventBus
import me.rerere.rikkahub.data.voice.ChatVoiceReplyAudioGenerator
import me.rerere.rikkahub.data.voice.ChatVoiceReplyMaterializer
import me.rerere.rikkahub.service.StorageCleanupService
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.service.UnreadConversationTracker
import me.rerere.rikkahub.service.MomentsNotifications
import me.rerere.rikkahub.service.MomentsReplyProcessor
import me.rerere.rikkahub.service.ModelCatalogAutoSync
import me.rerere.rikkahub.service.MomentsReplyScheduler
import me.rerere.rikkahub.utils.EmojiData
import me.rerere.rikkahub.utils.EmojiUtils
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.utils.SoundEffectPlayer
import me.rerere.rikkahub.utils.UpdateChecker
import me.rerere.tts.provider.TTSManager
import me.rerere.weather.WeatherRepository
import org.koin.dsl.module
import org.koin.core.module.dsl.singleOf

val appModule = module {
    single<Json> { JsonInstant }

    single {
        Highlighter(get())
    }

    single {
        AppEventBus()
    }

    single {
        LocalTools(get(), get(), get(), get(), get(), get())
    }

    singleOf(::StorageCleanupService)
    singleOf(::ModelCatalogAutoSync)
    singleOf(::ImageReferenceStore)

    single {
        ImageGenerationService(get(), get())
    }

    single {
        ChatToolFactory(
            localTools = get(),
            mcpManager = get(),
            skillManager = get(),
            imageGenerationService = get(),
            settingsStore = get(),
            filesManager = get(),
        )
    }

    single {
        WeatherRepository(get(), get())
    }

    single {
        UpdateChecker(get())
    }

    single {
        AppScope()
    }

    singleOf(::MomentsReplyProcessor)
    singleOf(::MomentsReplyScheduler)
    singleOf(::MomentsNotifications)

    single<EmojiData> {
        EmojiUtils.loadEmoji(get())
    }

    single {
        TTSManager(get())
    }

    single {
        ChatVoiceReplyAudioGenerator(get(), get())
    }

    single {
        ChatVoiceReplyMaterializer(get())
    }

    single {
        Firebase.crashlytics
    }

    single {
        Firebase.remoteConfig
    }

    single {
        Firebase.analytics
    }

    single {
        SoundEffectPlayer(get())
    }

    single {
        AILoggingManager()
    }

    single { UnreadConversationTracker.create(get(), get(), get(), get()) }
    single {
        ChatService(
            unreadTracker = get(),
            context = get(),
            appScope = get(),
            settingsStore = get(),
            conversationRepo = get(),
            memoryRepository = get(),
            generationHandler = get(),
            templateTransformer = get(),
            providerManager = get(),
            chatToolFactory = get(),
            mcpManager = get(),
            filesManager = get(),
            momentRepository = get(),
            anonymousQuestionRepository = get(),
            chatVoiceReplyMaterializer = get(),
            skillManager = get(),
        )
    }

}
