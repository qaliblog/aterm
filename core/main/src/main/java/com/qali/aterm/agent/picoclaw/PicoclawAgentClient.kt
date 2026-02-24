package com.qali.aterm.agent.picoclaw

import android.util.Log
import com.qali.aterm.agent.client.AgentEvent
import com.qali.aterm.agent.core.FunctionCall
import com.qali.aterm.agent.tools.ToolResult
import com.qali.aterm.api.ApiProviderManager
import com.qali.aterm.api.ApiProviderType
import com.rk.libcommons.application
import com.rk.settings.Settings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.io.FileOutputStream

/**
 * PicoclawAgentClient executes the picoclaw Go binary to handle agent tasks.
 * It manages the picoclaw configuration file (~/.picoclaw/config.json) based on app settings.
 */
class PicoclawAgentClient(
    private val workspaceRoot: String,
    private val binaryPath: String
) {
    private val TAG = "PicoclawAgentClient"

    /**
     * Send a message to Picoclaw agent and stream the response.
     */
    suspend fun sendMessage(
        userMessage: String,
        onChunk: (String) -> Unit,
        onToolCall: (FunctionCall) -> Unit,
        onToolResult: (String, Map<String, Any>) -> Unit
    ): Flow<AgentEvent> = flow {
        Log.d(TAG, "sendMessage: $userMessage")

        // 1. Ensure binary is present (In a real app, this would be in assets)
        // Since this is a dev environment, we assume the binary is already placed in filesDir/picoclaw
        // but let's check it.
        val binaryFile = File(binaryPath)
        if (!binaryFile.exists()) {
            Log.e(TAG, "Picoclaw binary not found at $binaryPath")
            emit(AgentEvent.Error("Picoclaw binary not found. Please ensure it's built and placed in the app files directory."))
            return@flow
        }
        if (!binaryFile.canExecute()) {
            binaryFile.setExecutable(true)
        }

        // 2. Ensure config directory exists and generate config.json
        val configDir = File(application!!.filesDir, ".picoclaw")
        if (!configDir.exists()) {
            configDir.mkdirs()
        }
        val configFile = File(configDir, "config.json")

        try {
            generateConfig(configFile)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to generate Picoclaw config", e)
            emit(AgentEvent.Error("Failed to generate configuration: ${e.message}"))
            return@flow
        }

        // 3. Execute Picoclaw binary in agent mode
        emit(AgentEvent.Chunk("🚀 Starting Picoclaw Agent... \n"))

        withContext(Dispatchers.IO) {
            try {
                val command = mutableListOf(binaryPath, "agent", "-m", userMessage)

                Log.d(TAG, "Executing: ${command.joinToString(" ")}")

                val processBuilder = ProcessBuilder(command)
                    .directory(File(workspaceRoot))
                    .redirectErrorStream(true)

                // Set home env so picoclaw finds its config
                processBuilder.environment()["HOME"] = application!!.filesDir.absolutePath

                val process = processBuilder.start()
                val inputStream = process.inputStream

                val buffer = ByteArray(1024)
                var bytesRead: Int

                while (inputStream.read(buffer).also { bytesRead = it } != -1) {
                    val chunk = String(buffer, 0, bytesRead)
                    Log.d(TAG, "Picoclaw chunk: $chunk")

                    // In a more advanced version, Picoclaw would output JSON events for tools.
                    // For now, we treat everything as text chunks.
                    onChunk(chunk)
                    emit(AgentEvent.Chunk(chunk))
                }

                val exitCode = process.waitFor()
                if (exitCode != 0) {
                    Log.e(TAG, "Picoclaw exited with code $exitCode")
                    // Don't emit error if we already got some content, might just be a graceful exit issue
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error executing Picoclaw", e)
                emit(AgentEvent.Error("Execution error: ${e.message}"))
            }
        }

        emit(AgentEvent.Done)
    }

    /**
     * Generates Picoclaw config.json based on app settings and Gemini API list.
     */
    private fun generateConfig(configFile: File) {
        val currentProvider = ApiProviderManager.getCurrentProvider()
        val activeKeys = currentProvider.getActiveKeys()
        val model = ApiProviderManager.getCurrentModel()

        val configJson = JSONObject()

        // Agents Defaults
        val agentsObj = JSONObject()
        val defaultsObj = JSONObject()
        defaultsObj.put("provider", getPicoclawProviderName(currentProvider.type))
        defaultsObj.put("model", model)
        defaultsObj.put("workspace", workspaceRoot)
        defaultsObj.put("max_tokens", ApiProviderManager.getCurrentMaxTokens())
        defaultsObj.put("temperature", ApiProviderManager.getCurrentTemperature().toDouble())
        agentsObj.put("defaults", defaultsObj)
        configJson.put("agents", agentsObj)

        // Providers
        val providersObj = JSONObject()

        // Add current provider
        val providerConfig = JSONObject()
        if (activeKeys.size > 1) {
            val keysArray = JSONArray()
            activeKeys.forEach { keysArray.put(it.key) }
            providerConfig.put("api_keys", keysArray)
        } else if (activeKeys.size == 1) {
            providerConfig.put("api_key", activeKeys[0].key)
        }

        val baseUrl = ApiProviderManager.getCurrentBaseUrl()
        if (baseUrl.isNotEmpty()) {
            providerConfig.put("api_base", baseUrl)
        }

        val providerKey = getPicoclawProviderKey(currentProvider.type)
        providersObj.put(providerKey, providerConfig)

        // Ensure Gemini is included if it's not the current provider but has keys
        if (currentProvider.type != ApiProviderType.GOOGLE) {
            val geminiProvider = ApiProviderManager.getProviders()[ApiProviderType.GOOGLE]
            if (geminiProvider != null && geminiProvider.getActiveKeys().isNotEmpty()) {
                val geminiConfig = JSONObject()
                val gKeys = geminiProvider.getActiveKeys()
                if (gKeys.size > 1) {
                    val keysArray = JSONArray()
                    gKeys.forEach { keysArray.put(it.key) }
                    geminiConfig.put("api_keys", keysArray)
                } else {
                    geminiConfig.put("api_key", gKeys[0].key)
                }
                geminiConfig.put("api_base", "https://generativelanguage.googleapis.com/v1beta")
                providersObj.put("gemini", geminiConfig)
            }
        }

        // Offline models support (Ollama)
        if (Settings.use_ollama) {
            val ollamaConfig = JSONObject()
            ollamaConfig.put("api_base", "http://${Settings.ollama_host}:${Settings.ollama_port}/v1")
            providersObj.put("ollama", ollamaConfig)
        }

        configJson.put("providers", providersObj)

        // Save to file
        configFile.writeText(configJson.toString(2))
        Log.d(TAG, "Generated config at ${configFile.absolutePath}")
    }

    private fun getPicoclawProviderName(type: ApiProviderType): String {
        return when (type) {
            ApiProviderType.OPENAI -> "openai"
            ApiProviderType.ANTHROPIC -> "anthropic"
            ApiProviderType.GOOGLE -> "gemini"
            ApiProviderType.BUILTIN_LOCAL -> "ollama"
            else -> "openai"
        }
    }

    private fun getPicoclawProviderKey(type: ApiProviderType): String {
        return when (type) {
            ApiProviderType.OPENAI -> "openai"
            ApiProviderType.ANTHROPIC -> "anthropic"
            ApiProviderType.GOOGLE -> "gemini"
            ApiProviderType.BUILTIN_LOCAL -> "ollama"
            else -> "openai"
        }
    }
}
