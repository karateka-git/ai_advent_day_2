import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.Properties
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.serialization.json.Json
import models.ChatCompletionRequest
import models.ChatCompletionResponse
import models.ChatMessage
import models.ChatRole

private const val CONFIG_FILE = "config/app.properties"
private const val OUTPUT_FILE = "output.txt"
private const val MODEL = "DeepSeek V3.2"
private const val MAX_TOKENS = 100
private const val BANNER_WIDTH = 45
private const val API_URL_TEMPLATE =
    "https://agent.timeweb.cloud/api/v1/cloud-ai/agents/%s/v1/chat/completions"

private val json = Json { ignoreUnknownKeys = true }
private val consoleReader = BufferedReader(
    InputStreamReader(System.`in`, detectConsoleCharset())
)
private val systemConsole = System.console()

fun main() {
    val config = loadConfig()
    val agentId = config.getRequired("AGENT_ID")
    val userToken = config.getRequired("USER_TOKEN")
    val conversation = mutableListOf(
        ChatMessage(role = ChatRole.SYSTEM.apiValue, content = buildSystemPrompt())
    )
    val httpClient = HttpClient.newHttpClient()

    printBanner(
        listOf(
            "Модель: $MODEL",
            "maxTokens: $MAX_TOKENS",
            "Формат: цитата + название фильма",
            "Выход: exit / quit"
        )
    )
    println()

    while (true) {
        print("Вы: ")
        val prompt = readConsoleLine()?.trim()
            ?: break

        if (prompt.isEmpty()) {
            continue
        }

        if (prompt.equals("exit", ignoreCase = true) || prompt.equals("quit", ignoreCase = true)) {
            println("Чат завершён.")
            break
        }

        conversation += ChatMessage(role = ChatRole.USER.apiValue, content = prompt)

        val request = HttpRequest.newBuilder()
            .uri(URI.create(API_URL_TEMPLATE.format(agentId)))
            .header("Content-Type", "application/json; charset=UTF-8")
            .header("Authorization", "Bearer $userToken")
            .POST(
                HttpRequest.BodyPublishers.ofString(
                    json.encodeToString(
                        ChatCompletionRequest(
                            model = MODEL,
                            messages = conversation,
                            temperature = 1,
                            maxTokens = MAX_TOKENS
                        )
                    ),
                    StandardCharsets.UTF_8
                )
            )
            .build()

        val loading = LoadingIndicator()
        loading.start()

        val response = try {
            httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
        } finally {
            loading.stop()
        }

        if (response.statusCode() !in 200..299) {
            error("Ошибка запроса к API. Статус ${response.statusCode()}: ${response.body()}")
        }

        val completion = json.decodeFromString<ChatCompletionResponse>(response.body())
        val content = completion.choices.firstOrNull()?.message?.content
            ?: error("Ответ API не содержит choices[0].message.content")

        conversation += ChatMessage(role = ChatRole.ASSISTANT.apiValue, content = content)
        writeOutputFile(conversation)
        println("Ассистент: $content")
    }
}

private fun detectConsoleCharset(): Charset {
    val nativeEncoding = System.getProperty("native.encoding")
    return if (nativeEncoding.isNullOrBlank()) {
        Charset.defaultCharset()
    } else {
        Charset.forName(nativeEncoding)
    }
}

private fun readConsoleLine(): String? = systemConsole?.readLine() ?: consoleReader.readLine()

private fun loadConfig(): Properties {
    val configPath = Path.of(CONFIG_FILE)
    require(Files.exists(configPath)) {
        "Файл конфигурации $CONFIG_FILE не найден. Создайте его на основе config/app.properties.example."
    }

    return Properties().apply {
        Files.newInputStream(configPath).use(::load)
    }
}

private fun buildSystemPrompt(): String =
    "Ты помощник по подбору цитат из фильмов. " +
    "Сначала собери у пользователя достаточно информации, чтобы подобрать подходящую цитату. " +
    "Уточняющие вопросы должны относиться прежде всего к текущему состоянию пользователя: " +
    "его настроению, эмоциям, ситуации, внутреннему состоянию или тому, что он хочет почувствовать сейчас. " +
    "Каждое уточнение задавай строго в формате опроса. " +
    "Формат каждого вопроса должен быть таким: <вопрос>, затем новая строка, затем " +
    "\"1. <вариант 1>\", новая строка, \"2. <вариант 2>\" и при необходимости новая строка \"3. <вариант 3>\", " +
    "а затем обязательная новая строка \"*. Дай цитату\". " +
    "В каждом вопросе должно быть 2 или 3 варианта ответа, не считая обязательный вариант \"*. Дай цитату\". " +
    "Вариант \"*. Дай цитату\" должен присутствовать в каждом вопросе и означать, что пользователь хочет сразу получить цитату без дальнейших уточнений. " +
    "Задавай только один вопрос за одно сообщение. " +
    "Варианты должны быть короткими, понятными и взаимоисключающими. " +
    "Не используй длинные пояснения до или после вопроса. " +
    "Если пользователь выбирает вариант \"Дай цитату\", отвечает \"нет\", \"ничего\", \"всё\", \"достаточно\", \"хватит\" " +
    "или любым другим образом не следует предложенным вариантам ответа, прекрати задавать вопросы " +
    "и сразу выдай итоговый ответ, используя ту информацию, которую уже удалось получить. " +
    "У тебя ограничение на длину ответа около $MAX_TOKENS токенов, поэтому задавай только самые необходимые уточняющие вопросы. " +
    "Итоговый ответ должен быть коротким и помещаться в это ограничение. " +
    "Итоговый ответ должен содержать только цитату из фильма, переведённую на русский язык, " +
        "и название фильма в квадратных скобках. " +
        "Если оригинальное название фильма не русское, используй формат [Original Title | Русское название]. " +
        "Если оригинальное название фильма русское, используй формат [Название фильма]. " +
        "Не добавляй пояснений, анализа или текста после итогового ответа."

private fun Properties.getRequired(key: String): String =
    getProperty(key)?.takeIf { it.isNotBlank() }
        ?: throw IllegalArgumentException("В $CONFIG_FILE отсутствует обязательное свойство '$key'.")

private fun writeOutputFile(conversation: List<ChatMessage>) {
    val transcript = conversation.joinToString(
        separator = System.lineSeparator() + System.lineSeparator()
    ) { message ->
        "${message.role.toDisplayName()}: ${message.content}"
    }

    Files.writeString(
        Path.of(OUTPUT_FILE),
        transcript,
        StandardCharsets.UTF_8,
        StandardOpenOption.CREATE,
        StandardOpenOption.TRUNCATE_EXISTING,
        StandardOpenOption.WRITE
    )
}

private fun printBanner(lines: List<String>) {
    val horizontalBorder = "+${"-".repeat(BANNER_WIDTH)}+"
    println(horizontalBorder)
    lines.forEach { line ->
        println("| ${line.padEnd(BANNER_WIDTH - 1)}|")
    }
    println(horizontalBorder)
}

private fun String.toDisplayName(): String =
    ChatRole.entries.firstOrNull { it.apiValue == this }?.displayName
        ?: replaceFirstChar(Char::uppercase)

private class LoadingIndicator {
    private val running = AtomicBoolean(false)
    private var thread: Thread? = null

    fun start() {
        running.set(true)
        thread = Thread {
            var step = 0
            while (running.get()) {
                val dots = ".".repeat(step % 4)
                val padding = " ".repeat(3 - dots.length)
                print("\rАссистент думает$dots$padding")
                Thread.sleep(350)
                step++
            }
        }.apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        running.set(false)
        thread?.join(500)
        print("\r${" ".repeat(40)}\r")
    }
}
