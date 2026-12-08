package me.rerere.rikkahub.di

import android.content.Context
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.http.HttpHeaders
import io.pebbletemplates.pebble.PebbleEngine
import kotlinx.serialization.json.Json
import me.rerere.rikkahub.AppScope
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.providers.GeminiOAuthTokenProvider
import me.rerere.common.http.RequestLogPrivacy
import me.rerere.common.http.AcceptLanguageBuilder
import me.rerere.rikkahub.BuildConfig
import me.rerere.rikkahub.data.ai.AIRequestInterceptor
import me.rerere.rikkahub.data.ai.RequestLoggingInterceptor
import me.rerere.rikkahub.data.ai.gemini.GeminiOAuthAccountRepository
import me.rerere.rikkahub.data.ai.gemini.GeminiOAuthLoginService
import me.rerere.rikkahub.data.ai.openai.OpenAICodexAuthService
import me.rerere.rikkahub.data.ai.transformers.AssistantTemplateLoader
import me.rerere.rikkahub.data.ai.GenerationHandler
import me.rerere.rikkahub.data.ai.tools.ToolCatalog
import me.rerere.rikkahub.data.ai.tools.McpToolEmbeddingCache
import me.rerere.rikkahub.data.ai.tools.McpToolSemanticSearch
import me.rerere.rikkahub.data.ai.tools.ToolSearchIndex
import me.rerere.rikkahub.data.ai.tools.ToolUsageStatsStore
import me.rerere.rikkahub.data.ai.transformers.TemplateTransformer
import me.rerere.rikkahub.data.api.RikkaHubAPI
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.AppDatabaseFactory
import me.rerere.rikkahub.data.db.fts.MessageFtsManager
import me.rerere.rikkahub.data.ai.mcp.McpManager
import me.rerere.rikkahub.data.sync.BackupManager
import me.rerere.rikkahub.data.sync.webdav.WebDavSync
import me.rerere.search.SearchService
import me.rerere.rikkahub.data.sync.S3Sync
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.logging.HttpLoggingInterceptor
import org.koin.dsl.module
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory
import java.util.Locale
import java.util.concurrent.TimeUnit

val dataSourceModule = module {
    single {
        SettingsStore(context = get(), scope = get())
    }

    single {
        AppDatabaseFactory.create(get())
    }

    single {
        AssistantTemplateLoader(settingsStore = get())
    }

    single {
        PebbleEngine.Builder()
            .loader(get<AssistantTemplateLoader>())
            .defaultLocale(Locale.getDefault())
            .autoEscaping(false)
            .build()
    }

    single { TemplateTransformer(engine = get(), settingsStore = get()) }

    single {
        get<AppDatabase>().conversationDao()
    }

    single {
        get<AppDatabase>().memoryDao()
    }

    single {
        get<AppDatabase>().genMediaDao()
    }

    single {
        get<AppDatabase>().messageNodeDao()
    }

    single {
        get<AppDatabase>().managedFileDao()
    }

    single {
        get<AppDatabase>().favoriteDao()
    }

    single {
        get<AppDatabase>().momentDao()
    }

    single {
        get<AppDatabase>().anonymousQuestionDao()
    }

    single {
        MessageFtsManager(get(), get<AppScope>())
    }

    single { ToolCatalog() }
    single {
        val providers = get<ProviderManager>()
        McpToolSemanticSearch(
            cache = McpToolEmbeddingCache(get<Context>().cacheDir),
            providerFor = providers::getProviderByType,
        )
    }
    single { ToolSearchIndex(get(), get()) }
    single { ToolUsageStatsStore(get()) }

    single { McpManager(settingsStore = get(), appScope = get(), filesManager = get(), toolSearchIndex = get()) }

    single {
        BackupManager(
            context = get(),
            database = get(),
            settingsStore = get(),
            json = get(),
        )
    }

    single {
        GenerationHandler(
            context = get(),
            providerManager = get(),
            json = get(),
            memoryRepo = get(),
            conversationRepo = get(),
            aiLoggingManager = get(),
            toolCatalog = get(),
            toolSearchIndex = get(),
            toolUsageStatsStore = get(),
        )
    }

    single {
        ConnectionPool(maxIdleConnections = 5, keepAliveDuration = 60, TimeUnit.SECONDS)
    }

    single<OkHttpClient> {
        val acceptLang = AcceptLanguageBuilder.fromAndroid(get())
            .build()
        val httpLogging = HttpLoggingInterceptor().apply {
            level = HttpLoggingInterceptor.Level.HEADERS
            redactHeader("Authorization")
            redactHeader("Proxy-Authorization")
            redactHeader("X-Api-Key")
            redactHeader("Cookie")
            redactHeader("Set-Cookie")
            redactHeader("ChatGPT-Account-Id")
        }
        OkHttpClient.Builder()
            .connectionPool(get())
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .writeTimeout(120, TimeUnit.SECONDS)
            .followSslRedirects(true)
            .followRedirects(true)
            .retryOnConnectionFailure(true)
            .addInterceptor { chain ->
                val originalRequest = chain.request()
                val requestBuilder = originalRequest.newBuilder()
                    .addHeader(HttpHeaders.AcceptLanguage, acceptLang)

                if (originalRequest.header(HttpHeaders.UserAgent) == null) {
                    requestBuilder.addHeader(HttpHeaders.UserAgent, "RikkaHub-Android/${BuildConfig.VERSION_NAME}")
                }

                chain.proceed(requestBuilder.build())
            }
            .addNetworkInterceptor { chain ->
                val request = chain.request()
                val contentTypeHeader = request.header("Content-Type")
                if (
                    contentTypeHeader != null &&
                    contentTypeHeader.contains(";") &&
                    contentTypeHeader.substringBefore(";").trim().equals("application/json", ignoreCase = true)
                ) {
                    chain.proceed(
                        request.newBuilder()
                            .header("Content-Type", contentTypeHeader.substringBefore(";").trim())
                            .build()
                    )
                } else {
                    chain.proceed(request)
                }
            }
            .addNetworkInterceptor(RequestLoggingInterceptor())
            .addInterceptor(AIRequestInterceptor(remoteConfig = get()))
            .addInterceptor { chain ->
                if (chain.request().tag(RequestLogPrivacy::class.java) != null) chain.proceed(chain.request())
                else httpLogging.intercept(chain)
            }
            .build().also { SearchService.init(it, get()) }
    }

    single {
        OpenAICodexAuthService(
            httpClient = get(),
            settingsStore = get(),
        )
    }

    single {
        GeminiOAuthAccountRepository(
            context = get(),
            client = get(),
            json = get(),
        )
    }

    single<GeminiOAuthTokenProvider> { get<GeminiOAuthAccountRepository>() }

    single {
        GeminiOAuthLoginService(
            context = get(),
            accountRepository = get(),
        )
    }

    single {
        ProviderManager(
            client = get(),
            context = get(),
            openAICodexTokenProvider = get<OpenAICodexAuthService>(),
            geminiOAuthTokenProvider = get<GeminiOAuthTokenProvider>(),
        )
    }

    single {
        WebDavSync(
            backupManager = get(),
            context = get(),
            httpClient = get(),
        )
    }

    single<HttpClient> {
        val connectionPool = get<ConnectionPool>()
        HttpClient(OkHttp) {
            engine {
                config {
                    connectionPool(connectionPool)
                    connectTimeout(20, TimeUnit.SECONDS)
                    readTimeout(120, TimeUnit.SECONDS)
                    writeTimeout(120, TimeUnit.SECONDS)
                    followSslRedirects(true)
                    followRedirects(true)
                    retryOnConnectionFailure(true)
                }
            }
        }
    }

    single {
        S3Sync(
            backupManager = get(),
            context = get(),
            httpClient = get(),
        )
    }

    single<Retrofit> {
        Retrofit.Builder()
            .baseUrl("https://api.rikka-ai.com")
            .addConverterFactory(get<Json>().asConverterFactory("application/json; charset=UTF8".toMediaType()))
            .build()
    }

    single<RikkaHubAPI> {
        get<Retrofit>().create(RikkaHubAPI::class.java)
    }
}
