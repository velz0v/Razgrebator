package com.example.razgrebator

import android.Manifest
import android.app.AlertDialog
import android.content.ContentUris
import android.content.ContentValues
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import android.view.MotionEvent
import android.view.View
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.bumptech.glide.Glide
import com.example.razgrebator.databinding.ActivityMainBinding
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.Collections
import java.util.Random
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

const val REQUEST_CODE_PERMISSIONS = 1001
const val FOLDER_NAME = "Разgreбатор"
const val FOLDER_DELETE_NAME = "Разgreбатор на удаление"
private const val PREFS_NAME = "razgrebator_prefs"
private const val KEY_CURRENT_INDEX = "current_index"
private const val KEY_VIEWED_IDS = "viewed_ids"

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: SharedPreferences
    private lateinit var safetyHandler: Handler

    private var photoList: MutableList<PhotoItem> = mutableListOf()
    private var currentIndex = 0

    private var startX: Float = 0f
    private var startY: Float = 0f
    private var isProcessing = false

    private val screenWidth: Float
        get() = resources.displayMetrics.widthPixels.toFloat()
    private val screenHeight: Float
        get() = resources.displayMetrics.heightPixels.toFloat()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        safetyHandler = Handler(Looper.getMainLooper())
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.btnReset.setOnClickListener {
            resetProgress()
            loadPhotos()
        }

        binding.cardRoot.setOnTouchListener { _, event ->
            if (isProcessing) return@setOnTouchListener true
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    startX = event.rawX
                    startY = event.rawY
                    resetCardTransform()
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - startX
                    val dy = event.rawY - startY
                    handleMove(dx, dy)
                    true
                }
                MotionEvent.ACTION_UP -> {
                    val dx = event.rawX - startX
                    val dy = event.rawY - startY
                    handleUp(dx, dy)
                    true
                }
                else -> false
            }
        }

        checkPermissionsAndLoad()
    }

    private fun resetCardTransform() {
        binding.cardRoot.translationX = 0f
        binding.cardRoot.translationY = 0f
        binding.cardRoot.rotation = 0f
        binding.cardRoot.alpha = 1f
        binding.overlayLeft.alpha = 0f
        binding.overlayRight.alpha = 0f
        binding.overlayUp.alpha = 0f
    }

    private fun checkPermissionsAndLoad() {
        val permissions = mutableListOf<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_MEDIA_IMAGES) != PackageManager.PERMISSION_GRANTED) {
            permissions.add(Manifest.permission.READ_MEDIA_IMAGES)
        }
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.S_V2) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
                permissions.add(Manifest.permission.READ_EXTERNAL_STORAGE)
            }
        }

        if (permissions.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, permissions.toTypedArray(), REQUEST_CODE_PERMISSIONS)
        } else {
            loadPhotos()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_CODE_PERMISSIONS) {
            if (grantResults.isNotEmpty() && grantResults.all { it == PackageManager.PERMISSION_GRANTED }) {
                loadPhotos()
            } else {
                Toast.makeText(this, getString(R.string.perm_rationale), Toast.LENGTH_LONG).show()
                finish()
            }
        }
    }

    private fun loadPhotos() {
        thread {
            val viewedIds = loadViewedIds()
            val allItems = mutableListOf<PhotoItem>()
            val projection = arrayOf(
                MediaStore.Images.Media._ID,
                MediaStore.Images.Media.DISPLAY_NAME,
                MediaStore.Images.Media.SIZE
            )
            val selection = buildSelection()
            val sortOrder = "${MediaStore.Images.Media.DATE_TAKEN} DESC"

            try {
                contentResolver.query(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    projection,
                    selection,
                    null,
                    sortOrder
                )?.use { cursor ->
                    while (cursor.moveToNext()) {
                        val id = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID))
                        if (id in viewedIds) continue
                        val name = cursor.getString(cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DISPLAY_NAME))
                        val size = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.Images.Media.SIZE))
                        allItems.add(PhotoItem(id, name, size, null))
                    }
                }
            } catch (e: Exception) {
                Log.e("Razgrebator", "Error loading photos", e)
            }

            val newItems = allItems.filter { !it.name.contains(FOLDER_NAME, ignoreCase = true) && !it.name.contains(FOLDER_DELETE_NAME, ignoreCase = true) }
            Collections.shuffle(newItems, Random(System.currentTimeMillis()))

            Handler(Looper.getMainLooper()).post {
                photoList = newItems.toMutableList()
                currentIndex = if (photoList.isEmpty()) 0 else prefs.getInt(KEY_CURRENT_INDEX, 0).coerceIn(0, photoList.size - 1)
                if (photoList.isEmpty()) {
                    showSessionFinishedDialog()
                } else {
                    showPhoto(currentIndex)
                }
            }
        }
    }

    private fun buildSelection(): String {
        val sb = StringBuilder("${MediaStore.Images.Media.SIZE} > 0")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            sb.append(" AND ${MediaStore.Images.Media.IS_TRASHED} != 1")
        }
        return sb.toString()
    }

    private fun loadViewedIds(): Set<Long> {
        val str = prefs.getString(KEY_VIEWED_IDS, "") ?: return emptySet()
        return str.split(",").filter { it.isNotEmpty() }.map { it.toLongOrNull() }.filterNotNull().toSet()
    }

    private fun saveProgress() {
        val editor = prefs.edit()
        editor.putInt(KEY_CURRENT_INDEX, currentIndex)
        editor.putString(KEY_VIEWED_IDS, loadViewedIds().joinToString(","))
        editor.apply()
    }

    private fun markViewed(id: Long) {
        val viewed = loadViewedIds()
        prefs.edit().putString(KEY_VIEWED_IDS, (viewed + id).joinToString(",")).apply()
    }

    private fun showSessionFinishedDialog() {
        AlertDialog.Builder(this)
            .setTitle("Разгребание завершено")
            .setMessage("Все доступные фотографии просмотрены.\nНачать заново? (сбросит историю просмотров)")
            .setPositiveButton("Сбросить и начать заново") { _, _ ->
                resetProgress()
                loadPhotos()
            }
            .setNegativeButton("Выйти") { _, _ -> finish() }
            .setCancelable(false)
            .show()
    }

    private fun resetProgress() {
        prefs.edit().remove(KEY_CURRENT_INDEX).remove(KEY_VIEWED_IDS).apply()
        currentIndex = 0
    }

    private fun showPhoto(index: Int) {
        if (photoList.isEmpty() || index >= photoList.size) {
            showSessionFinishedDialog()
            return
        }
        isProcessing = false
        resetCardTransform()
        val item = photoList[index]
        val uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, item.id)
        Glide.with(this)
            .load(uri)
            .fitCenter()
            .into(binding.ivPhoto)
    }

    private fun handleMove(dx: Float, dy: Float) {
        val card = binding.cardRoot
        val threshold = 80f

        binding.overlayLeft.alpha = 0f
        binding.overlayRight.alpha = 0f
        binding.overlayUp.alpha = 0f

        val absDx = abs(dx)
        val absDy = abs(dy)

        card.translationX = dx * 0.3f
        card.translationY = dy * 0.3f

        if (absDy > absDx && absDy > threshold) {
            card.rotation = dx * 0.1f
            val alpha = min(absDy / 300f, 0.6f)
            binding.overlayUp.alpha = if (dy < 0) alpha else 0f
        } else if (absDx > threshold) {
            card.rotation = dx * 0.5f
            val alpha = min(absDx / 300f, 0.6f)
            if (dx < 0) {
                binding.overlayLeft.alpha = alpha
            } else {
                binding.overlayRight.alpha = alpha
            }
        }
    }

    private fun handleUp(dx: Float, dy: Float) {
        if (isProcessing) return
        val card = binding.cardRoot
        val threshold = 140f
        val absDx = abs(dx)
        val absDy = abs(dy)

        if (absDy > absDx && absDy > threshold && dy < 0) {
            // Вверх — копировать в папку Разgreбатор
            isProcessing = true
            animateCard(card, dx * 0.3f, -screenHeight, dx * 0.1f) {
                copyPhotoToFolder(photoList[currentIndex])
            }
        } else if (absDx > threshold) {
            if (dx < 0) {
                // Влево — в корзину galerie, или в папку "Разgreбатор на удаление"
                isProcessing = true
                animateCard(card, -screenWidth, 0f, -25f) {
                    movePhotoToTrash(photoList[currentIndex])
                }
            } else {
                // Вправо — оставить
                isProcessing = true
                animateCard(card, screenWidth, 0f, 25f) {
                    goNext()
                }
            }
        } else {
            animateCard(card, 0f, 0f, 0f, null)
        }
    }

    private fun goNext() {
        markViewed(photoList[currentIndex].id)
        currentIndex++
        saveProgress()
        showPhoto(currentIndex)
    }

    private fun animateCard(card: View, endX: Float, endY: Float, rotation: Float, onEnd: (() -> Unit)?) {
        card.animate()
            .translationX(endX)
            .translationY(endY)
            .rotation(rotation)
            .alpha(0f)
            .setDuration(350)
            .setInterpolator(AccelerateDecelerateInterpolator())
            .withEndAction {
                if (onEnd != null) {
                    onEnd.invoke()
                } else {
                    isProcessing = false
                    resetCardTransform()
                }
                safetyHandler.postDelayed({ isProcessing = false }, 900)
            }
    }

    /** Переместить фото из галереи (корзина, иначе в папку "Разgreбатор на удаление" с удалением оригинала) */
    private fun movePhotoToTrash(item: PhotoItem) {
        val uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, item.id)

        // 1. Пробуем системную корзину (Android 10+)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                val values = ContentValues().apply { put(MediaStore.Images.Media.IS_TRASHED, 1) }
                val rowsUpdated = contentResolver.update(uri, values, null, null)
                Log.d("Razgrebator", "IS_TRASHED update rows: $rowsUpdated for id ${item.id}")
                if (rowsUpdated > 0) {
                    Log.d("Razgrebator", "Photo moved to system trash: ${item.name}")
                    Toast.makeText(this, "Перемещено в корзину galerie", Toast.LENGTH_SHORT).show()
                    goNext()
                    return
                } else {
                    Log.w("Razgrebator", "IS_TRASHED update returned 0 for id ${item.id}")
                }
            } catch (e: Exception) {
                Log.w("Razgrebator", "IS_TRASHED update failed for id ${item.id}: ${e.message}")
            }
        }

        // 2. Fallback: перемещаем в папку "Разgreбатор на удаление" и удаляем оригинал
        movePhotoToDeletionFolder(item)
    }

    /** Скопировать в папку "Разgreбатор на удаление" и удалить оригинал из galerie */
    private fun movePhotoToDeletionFolder(item: PhotoItem) {
        val sourceUri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, item.id)

        thread {
            var input: InputStream? = null
            var output: OutputStream? = null
            var copySucceeded = false
            try {
                input = contentResolver.openInputStream(sourceUri) ?: run {
                    Handler(Looper.getMainLooper()).post {
                        Toast.makeText(this@MainActivity, "Не удалось прочитать фото", Toast.LENGTH_SHORT).show()
                        goNext()
                    }
                    return@thread
                }
                val newContentValues = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, "${System.currentTimeMillis()}_${item.name}")
                    put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                    put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + File.separator + FOLDER_DELETE_NAME)
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
                val newUri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, newContentValues) ?: run {
                    Handler(Looper.getMainLooper()).post {
                        Toast.makeText(this@MainActivity, "Не удалось создать запись MediaStore", Toast.LENGTH_SHORT).show()
                        goNext()
                    }
                    return@thread
                }
                output = contentResolver.openOutputStream(newUri) ?: run {
                    Handler(Looper.getMainLooper()).post {
                        Toast.makeText(this@MainActivity, "Не удалось открыть выходной поток", Toast.LENGTH_SHORT).show()
                        goNext()
                    }
                    return@thread
                }
                val buffer = ByteArray(8192)
                var read: Int
                while (input.read(buffer).also { read = it } != -1) {
                    output.write(buffer, 0, read)
                }
                output.flush()
                val releaseValues = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
                contentResolver.update(newUri, releaseValues, null, null)
                copySucceeded = true
                Log.d("Razgrebator", "Copy to deletion folder succeeded: ${item.name}")

                // Удаляем оригинал из galerie
                var deleted = false
                try {
                    val deleteRows = contentResolver.delete(sourceUri, null, null)
                    Log.d("Razgrebator", "Original delete rows: $deleteRows for id ${item.id}")
                    deleted = deleteRows > 0
                } catch (e: Exception) {
                    Log.w("Razgrebator", "Original delete failed for id ${item.id}: ${e.message}")
                }

                // Если MediaStore delete не сработал, пробуем ещё раз через sourceUri
                if (!deleted && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    try {
                        val del2 = contentResolver.delete(sourceUri, null, null)
                        Log.d("Razgrebator", "Second delete attempt rows: $del2 for id ${item.id}")
                        if (del2 > 0) deleted = true
                    } catch (e: Exception) {
                        Log.w("Razgrebator", "Second delete attempt failed: ${e.message}")
                    }
                }

                Handler(Looper.getMainLooper()).post {
                    if (deleted) {
                        Toast.makeText(this@MainActivity, "Перемещено в папку \"$FOLDER_DELETE_NAME\"", Toast.LENGTH_SHORT).show()
                    } else {
                        Toast.makeText(this@MainActivity, "Скопировано в \"$FOLDER_DELETE_NAME\", оригинал не удалён", Toast.LENGTH_LONG).show()
                    }
                    goNext()
                }
            } catch (e: Exception) {
                Log.e("Razgrebator", "Deletion folder copy error", e)
                Handler(Looper.getMainLooper()).post {
                    Toast.makeText(this@MainActivity, "Не удалось переместить в корзину", Toast.LENGTH_SHORT).show()
                    goNext()
                }
            } finally {
                input?.close()
                output?.close()
            }
        }
    }

    /** Скопировать фото в папку galerie /Разgreбатор. Оригинал остаётся на месте. */
    private fun copyPhotoToFolder(item: PhotoItem) {
        val sourceUri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, item.id)
        thread {
            var input: InputStream? = null
            var output: OutputStream? = null
            try {
                input = contentResolver.openInputStream(sourceUri) ?: run {
                    Handler(Looper.getMainLooper()).post {
                        Toast.makeText(this@MainActivity, "Не удалось прочитать фото", Toast.LENGTH_SHORT).show()
                        goNext()
                    }
                    return@thread
                }
                val newContentValues = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, "${System.currentTimeMillis()}_${item.name}")
                    put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                    put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + File.separator + FOLDER_NAME)
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
                val newUri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, newContentValues) ?: run {
                    Handler(Looper.getMainLooper()).post {
                        Toast.makeText(this@MainActivity, "Не удалось создать запись MediaStore", Toast.LENGTH_SHORT).show()
                        goNext()
                    }
                    return@thread
                }
                output = contentResolver.openOutputStream(newUri) ?: run {
                    Handler(Looper.getMainLooper()).post {
                        Toast.makeText(this@MainActivity, "Не удалось открыть выходной поток", Toast.LENGTH_SHORT).show()
                        goNext()
                    }
                    return@thread
                }
                val buffer = ByteArray(8192)
                var read: Int
                while (input.read(buffer).also { read = it } != -1) {
                    output.write(buffer, 0, read)
                }
                output.flush()
                val releaseValues = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
                contentResolver.update(newUri, releaseValues, null, null)
                Handler(Looper.getMainLooper()).post {
                    Toast.makeText(this@MainActivity, "Скопировано в папку \"$FOLDER_NAME\"", Toast.LENGTH_SHORT).show()
                    goNext()
                }
            } catch (e: Exception) {
                Log.e("Razgrebator", "Copy error", e)
                Handler(Looper.getMainLooper()).post {
                    Toast.makeText(this@MainActivity, "Ошибка копирования: ${e.message}", Toast.LENGTH_SHORT).show()
                    goNext()
                }
            } finally {
                input?.close()
                output?.close()
            }
        }
    }
}

data class PhotoItem(val id: Long, val name: String, val size: Long, val path: String?)
