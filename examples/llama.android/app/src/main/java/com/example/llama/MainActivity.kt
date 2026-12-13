
package com.example.llama

import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.activity.addCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.arm.aichat.AiChat
import com.arm.aichat.InferenceEngine
import com.arm.aichat.gguf.GgufMetadata
import com.arm.aichat.gguf.GgufMetadataReader
import com.google.android.material.floatingactionbutton.FloatingActionButton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.util.UUID

class MainActivity : AppCompatActivity() {

    private lateinit var ggufTv: TextView
    private lateinit var messagesRv: RecyclerView
    private lateinit var userInputEt: EditText
    private lateinit var userActionFab: FloatingActionButton

    private var engine: InferenceEngine? = null
    private var engineReady = false
    private var isModelReady = false
    private var isLoadingModel = false

    private var generationJob: Job? = null
    private val messages = mutableListOf<Message>()
    private val messageAdapter = MessageAdapter(messages)
    private val lastAssistantMsg = StringBuilder()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContentView(R.layout.activity_main)

        onBackPressedDispatcher.addCallback {
            Log.w(TAG, "Back pressed")
            finish()
        }

        ggufTv = findViewById(R.id.gguf)
        messagesRv = findViewById(R.id.messages)
        userInputEt = findViewById(R.id.user_input)
        userActionFab = findViewById(R.id.fab)

        messagesRv.layoutManager = LinearLayoutManager(this).apply {
            stackFromEnd = true
        }
        messagesRv.adapter = messageAdapter

        userInputEt.isEnabled = false
        userActionFab.isEnabled = false

        ggufTv.text = "Initializing NOVA AI..."

        // Select a model by tapping the model status.
        ggufTv.setOnClickListener {
            if (!engineReady) {
                showToast("AI engine is still initializing")
            } else if (isLoadingModel || generationJob?.isActive == true) {
                showToast("Please wait until the current task finishes")
            } else {
                getContent.launch(arrayOf("*/*"))
            }
        }

        // The send button ONLY sends messages.
        userActionFab.setOnClickListener {
            handleUserInput()
        }

        // Initialize the native inference engine.
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val newEngine = AiChat.getInferenceEngine(applicationContext)

                withContext(Dispatchers.Main) {
                    engine = newEngine
                    engineReady = true
                    ggufTv.text = "NOVA AI • Tap to select a model"
                    showToast("NOVA AI is ready")
                }
            } catch (e: Exception) {
                Log.e(TAG, "Engine initialization failed", e)

                withContext(Dispatchers.Main) {
                    ggufTv.text = "Engine initialization failed"
                    showToast("Could not initialize AI engine")
                }
            }
        }
    }

    private val getContent = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        uri?.let { handleSelectedModel(it) }
    }

    private fun handleSelectedModel(uri: Uri) {
        val currentEngine = engine

        if (currentEngine == null || !engineReady) {
            showToast("AI engine is not ready")
            return
        }

        isLoadingModel = true
        isModelReady = false

        userInputEt.isEnabled = false
        userActionFab.isEnabled = false

        ggufTv.text = "Reading model information..."
        userInputEt.hint = "Loading model..."

        lifecycleScope.launch {
            try {
                val modelFile = withContext(Dispatchers.IO) {
                    val metadata = contentResolver.openInputStream(uri)?.use {
                        GgufMetadataReader.create().readStructuredMetadata(it)
                    } ?: throw Exception("Could not read model metadata")

                    val modelName = metadata.filename() + FILE_EXTENSION_GGUF

                    withContext(Dispatchers.Main) {
                        ggufTv.text = "Copying $modelName..."
                    }

                    val file = File(ensureModelsDirectory(), modelName)

                    if (!file.exists() || file.length() == 0L) {
                        contentResolver.openInputStream(uri)?.use { input ->
                            FileOutputStream(file).use { output ->
                                input.copyTo(output)
                            }
                        } ?: throw Exception("Could not open selected model")
                    }

                    file
                }

                withContext(Dispatchers.Main) {
                    ggufTv.text = "Loading ${modelFile.name}..."
                }

                withContext(Dispatchers.IO) {
                    currentEngine.loadModel(modelFile.path)
                }

                isModelReady = true

                ggufTv.text = "NOVA AI • ${modelFile.name}"
                userInputEt.hint = "Ask NOVA AI..."
                userInputEt.isEnabled = true
                userActionFab.isEnabled = true

                showToast("Model loaded successfully!")

            } catch (e: Exception) {
                Log.e(TAG, "Model loading failed", e)

                ggufTv.text = "Model loading failed • Tap to retry"
                userInputEt.hint = "Select a model first"

                showToast("Could not load model: ${e.message}")

            } finally {
                isLoadingModel = false
            }
        }
    }

    private fun handleUserInput() {
        if (!isModelReady) {
            showToast("Tap the model name above to select a GGUF model")
            return
        }

        if (generationJob?.isActive == true) {
            showToast("NOVA is still responding")
            return
        }

        val userMsg = userInputEt.text.toString().trim()

        if (userMsg.isEmpty()) {
            return
        }

        val currentEngine = engine ?: run {
            showToast("AI engine is unavailable")
            return
        }

        userInputEt.text.clear()
        userInputEt.isEnabled = false
        userActionFab.isEnabled = false

        // Add the user's message and an empty assistant message.
        messages.add(
            Message(UUID.randomUUID().toString(), userMsg, true)
        )

        lastAssistantMsg.clear()

        messages.add(
            Message(UUID.randomUUID().toString(), "", false)
        )

        messageAdapter.notifyItemRangeInserted(
            messages.size - 2,
            2
        )

        messagesRv.scrollToPosition(messages.size - 1)

        generationJob = lifecycleScope.launch(Dispatchers.Default) {
            try {
                currentEngine.sendUserPrompt(userMsg).collect { token ->

                    withContext(Dispatchers.Main) {
                        if (isFinishing || isDestroyed) return@withContext

                        lastAssistantMsg.append(token)

                        val lastIndex = messages.lastIndex

                        messages[lastIndex] = messages[lastIndex].copy(
                            content = lastAssistantMsg.toString()
                        )

                        messageAdapter.notifyItemChanged(lastIndex)

                        messagesRv.scrollToPosition(lastIndex)
                    }
                }

                withContext(Dispatchers.Main) {
                    if (lastAssistantMsg.isEmpty()) {
                        updateAssistantMessage("No response generated.")
                    }
                }

            } catch (e: CancellationException) {
                throw e

            } catch (e: Exception) {
                Log.e(TAG, "Generation failed", e)

                withContext(Dispatchers.Main) {
                    updateAssistantMessage(
                        "Sorry, generation failed: ${e.message ?: "Unknown error"}"
                    )
                }

            } finally {
                withContext(Dispatchers.Main) {
                    if (!isFinishing && !isDestroyed) {
                        userInputEt.isEnabled = isModelReady
                        userActionFab.isEnabled = isModelReady
                    }
                }
            }
        }
    }

    private fun updateAssistantMessage(content: String) {
        if (messages.isNotEmpty() && !messages.last().isUser) {
            val index = messages.lastIndex

            messages[index] = messages[index].copy(
                content = content
            )

            messageAdapter.notifyItemChanged(index)
            messagesRv.scrollToPosition(index)
        }
    }

    private fun ensureModelsDirectory(): File {
        return File(filesDir, DIRECTORY_MODELS).also {
            if (it.exists() && !it.isDirectory) {
                it.delete()
            }

            if (!it.exists()) {
                it.mkdirs()
            }
        }
    }

    private fun showToast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    override fun onStop() {
        generationJob?.cancel()
        super.onStop()
    }

    override fun onDestroy() {
        generationJob?.cancel()

        try {
            engine?.destroy()
        } catch (e: Exception) {
            Log.e(TAG, "Engine cleanup failed", e)
        }

        engine = null
        super.onDestroy()
    }

    companion object {
        private const val TAG = "NOVA_AI"
        private const val DIRECTORY_MODELS = "models"
        private const val FILE_EXTENSION_GGUF = ".gguf"
    }
}

fun GgufMetadata.filename() = when {
    basic.name != null -> {
        basic.name?.let { name ->
            basic.sizeLabel?.let { size ->
                "$name-$size"
            } ?: name
        }
    }

    architecture?.architecture != null -> {
        architecture?.architecture?.let { arch ->
            basic.uuid?.let { uuid ->
                "$arch-$uuid"
            } ?: "$arch-${System.currentTimeMillis()}"
        }
    }

    else -> {
        "model-${System.currentTimeMillis().toHexString()}"
    }
}
