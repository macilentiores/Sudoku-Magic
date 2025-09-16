package com.example.sudokumagic

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Rect // For ML Kit BoundingBox
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable // Added for clickable modifier
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton // For AlertDialog buttons
import androidx.compose.material3.TextField
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import coil.compose.AsyncImage
import com.example.sudokumagic.ui.theme.SudokuMagicTheme
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.*
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.sqrt

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            SudokuMagicTheme {
                Scaffold(modifier = Modifier.fillMaxSize()) { innerPadding ->
                    MainScreen(
                        modifier = Modifier.padding(innerPadding)
                    )
                }
            }
        }
    }
}

fun Context.createImageFile(): File {
    val timeStamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
    val imageFileName = "JPEG_" + timeStamp + "_"
    val storageDir = externalCacheDir ?: filesDir
    return File.createTempFile(imageFileName, ".jpg", storageDir)
}

fun calculateStandardDeviation(numbers: List<Float>, mean: Float): Float {
    if (numbers.size <= 1) return 0f // Standard deviation is 0 or undefined for 0 or 1 elements
    val variance = numbers.sumOf { (it - mean).toDouble().pow(2.0) } / numbers.size
    return sqrt(variance).toFloat()
}

fun processImageForSudoku(
    context: Context,
    imageUri: Uri,
    onResult: (Array<IntArray>) -> Unit,
    onError: (Exception) -> Unit
) {
    Log.d("SudokuMagic", "ENTERING processImageForSudoku with URI: $imageUri")

    val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    val image: InputImage
    try {
        Log.d("SudokuMagic", "Attempting InputImage.fromFilePath...")
        image = InputImage.fromFilePath(context, imageUri)
        Log.d("SudokuMagic", "InputImage.fromFilePath SUCCEEDED")
    } catch (e: IOException) {
        Log.e("SudokuMagic", "Error creating InputImage from URI: $imageUri", e)
        onError(e)
        return
    }

    Log.d("SudokuMagic", "Attempting recognizer.process(image)...")
    recognizer.process(image)
        .addOnSuccessListener { visionText ->
            Log.d("SudokuMagic", "recognizer.process SUCCEEDED")

            Log.d("SudokuMagicOCR", "--- Raw ML Kit Detections ---")
            if (visionText.textBlocks.isEmpty()) {
                Log.d("SudokuMagicOCR", "No text blocks detected by ML Kit.")
            }
            for (block in visionText.textBlocks) {
                for (line in block.lines) {
                    for (element in line.elements) {
                        Log.d("SudokuMagicOCR", "Element: '${element.text}', Box: ${element.boundingBox}")
                    }
                }
            }
            Log.d("SudokuMagicOCR", "--- End Raw ML Kit Detections ---")

            val processedGrid = Array(9) { IntArray(9) }
            val allPotentialDigits = mutableListOf<Pair<Rect, Int>>()

            for (block in visionText.textBlocks) {
                for (line in block.lines) {
                    for (element in line.elements) {
                        var currentText = element.text
                        val elementBoundingBox = element.boundingBox ?: continue // Skip if no bounding box

                        // Attempt to correct common misinterpretations
                        if (currentText.equals("B", ignoreCase = true)) currentText = "8"
                        if (currentText.equals("S", ignoreCase = true)) currentText = "5"
                        if (currentText.equals("O", ignoreCase = true)) currentText = "0"
                        if (currentText.equals("L", ignoreCase = true)) currentText = "1"
                        if (currentText.equals("G", ignoreCase = true)) currentText = "9"
                        if (currentText.equals("Z", ignoreCase = true)) currentText = "2"
                        if (currentText.equals("I", ignoreCase = true)) currentText = "1"


                        if (currentText.length == 1 && currentText.all { it.isDigit() }) {
                            val digit = currentText.toInt()
                            if (digit in 1..9) { // We only care about 1-9 for initial grid population
                                allPotentialDigits.add(Pair(elementBoundingBox, digit))
                            } else if (digit == 0) {
                                Log.d("SudokuMagicOCR", "Detected a '0' (original: ${element.text}), valid but ignored for Sudoku givens: Box $elementBoundingBox")
                            }
                        }
                    }
                }
            }

            if (allPotentialDigits.isEmpty()) {
                Log.d("SudokuMagic", "No potential digits found after initial processing and char correction.")
                onResult(processedGrid)
                return@addOnSuccessListener
            }

            val finalDigitsToProcess: List<Pair<Rect, Int>>
            val MIN_DIGITS_FOR_OUTLIER_REJECTION = 10 // Minimum digits to attempt outlier rejection
            val STD_DEV_THRESHOLD = 2.0 // Number of standard deviations for cutoff

            if (allPotentialDigits.size < MIN_DIGITS_FOR_OUTLIER_REJECTION) {
                Log.d("SudokuMagicOCR", "Too few digits (${allPotentialDigits.size}) to perform outlier rejection. Using all ${allPotentialDigits.size} potential digits.")
                finalDigitsToProcess = allPotentialDigits
            } else {
                Log.d("SudokuMagicOCR", "Attempting outlier rejection on ${allPotentialDigits.size} potential digits.")
                val centerPointsX = allPotentialDigits.map { it.first.centerX().toFloat() }
                val centerPointsY = allPotentialDigits.map { it.first.centerY().toFloat() }

                val meanX = centerPointsX.average().toFloat()
                val stdDevX = calculateStandardDeviation(centerPointsX, meanX)
                val meanY = centerPointsY.average().toFloat()
                val stdDevY = calculateStandardDeviation(centerPointsY, meanY)

                Log.d("SudokuMagicOCR", "Outlier stats: meanX=$meanX, stdDevX=$stdDevX, meanY=$meanY, stdDevY=$stdDevY")

                val coreDigits = mutableListOf<Pair<Rect, Int>>()
                for (digitInfo in allPotentialDigits) {
                    val centerX = digitInfo.first.centerX().toFloat()
                    val centerY = digitInfo.first.centerY().toFloat()
                    var isOutlier = false

                    // Check X dimension
                    if (stdDevX > 0.001f) { // Avoid issues with zero std dev if not truly zero
                        if (abs(centerX - meanX) > STD_DEV_THRESHOLD * stdDevX) {
                            isOutlier = true
                        }
                    }
                    // Check Y dimension (only if not already an outlier)
                    if (!isOutlier && stdDevY > 0.001f) { // Avoid issues with zero std dev
                        if (abs(centerY - meanY) > STD_DEV_THRESHOLD * stdDevY) {
                            isOutlier = true
                        }
                    }

                    if (!isOutlier) {
                        coreDigits.add(digitInfo)
                    } else {
                        Log.d("SudokuMagicOCR", "Rejecting outlier: $digitInfo, center=($centerX, $centerY)")
                    }
                }

                if (coreDigits.isEmpty() && allPotentialDigits.isNotEmpty()) {
                    Log.w("SudokuMagicOCR", "Outlier rejection resulted in zero core digits. Falling back to all ${allPotentialDigits.size} potential digits.")
                    finalDigitsToProcess = allPotentialDigits
                } else if (coreDigits.isNotEmpty()){
                    Log.d("SudokuMagicOCR", "Kept ${coreDigits.size} core digits after outlier rejection from ${allPotentialDigits.size}.")
                    finalDigitsToProcess = coreDigits
                } else { // coreDigits is empty AND allPotentialDigits was also empty (though caught earlier) or became empty
                    Log.d("SudokuMagicOCR", "No core digits and no fallback. Resulting in empty grid.")
                    finalDigitsToProcess = emptyList()
                }
            }

            if (finalDigitsToProcess.isEmpty()) {
                Log.d("SudokuMagic", "No digits left after outlier processing to form a grid.")
                onResult(processedGrid)
                return@addOnSuccessListener
            }

            var minX = Int.MAX_VALUE
            var minY = Int.MAX_VALUE
            var maxX = Int.MIN_VALUE
            var maxY = Int.MIN_VALUE

            for ((box, _) in finalDigitsToProcess) {
                minX = kotlin.math.min(minX, box.left)
                minY = kotlin.math.min(minY, box.top)
                maxX = kotlin.math.max(maxX, box.right)
                maxY = kotlin.math.max(maxY, box.bottom)
            }

            val gridWidth = (maxX - minX).toFloat()
            val gridHeight = (maxY - minY).toFloat()

            if (gridWidth == 0f || gridHeight == 0f) {
                Log.d("SudokuMagic", "Grid dimensions are zero after processing ${finalDigitsToProcess.size} digits.")
                onResult(processedGrid)
                return@addOnSuccessListener
            }

            val cellWidth = gridWidth / 9f
            val cellHeight = gridHeight / 9f

            for ((box, digit) in finalDigitsToProcess) {
                val centerX = box.centerX().toFloat()
                val centerY = box.centerY().toFloat()
                val normalizedX = centerX - minX
                val normalizedY = centerY - minY
                val col = (normalizedX / cellWidth).toInt().coerceIn(0, 8)
                val row = (normalizedY / cellHeight).toInt().coerceIn(0, 8)

                if (processedGrid[row][col] == 0) {
                    processedGrid[row][col] = digit
                } else {
                    Log.d("SudokuMagic", "Cell [$row][$col] already has ${processedGrid[row][col]}, attempting to place $digit. Keeping existing.")
                }
            }

            Log.d("SudokuMagic", "Extracted Sudoku Grid (after outlier rejection, from ${finalDigitsToProcess.size} digits):")
            for (i in 0..8) {
                Log.d("SudokuMagic", processedGrid[i].joinToString(" "))
            }
            onResult(processedGrid)

        }
        .addOnFailureListener { e ->
            Log.e("SudokuMagic", "recognizer.process FAILED - addOnFailureListener invoked", e)
            onError(e)
        }
}


// --- Sudoku Solver Logic ---
fun findEmptyLocation(board: Array<IntArray>): Pair<Int, Int>? {
    for (row in board.indices) {
        for (col in board[row].indices) {
            if (board[row][col] == 0) {
                return Pair(row, col)
            }
        }
    }
    return null // No empty location
}

fun isSafe(board: Array<IntArray>, row: Int, col: Int, num: Int): Boolean {
    // Check row
    for (c in board[row].indices) {
        if (board[row][c] == num) {
            return false
        }
    }
    // Check column
    for (r in board.indices) {
        if (board[r][col] == num) {
            return false
        }
    }
    // Check 3x3 subgrid
    val boxRowStart = row - row % 3
    val boxColStart = col - col % 3
    for (r in boxRowStart until boxRowStart + 3) {
        for (c in boxColStart until boxColStart + 3) {
            if (board[r][c] == num) {
                return false
            }
        }
    }
    return true // Number can be safely placed
}

fun solveSudoku(board: Array<IntArray>): Boolean {
    val emptyLocation = findEmptyLocation(board)
    if (emptyLocation == null) {
        return true // Puzzle is solved
    }

    val (row, col) = emptyLocation
    for (num in 1..9) {
        if (isSafe(board, row, col, num)) {
            board[row][col] = num
            if (solveSudoku(board)) {
                return true // Solution found
            }
            board[row][col] = 0 // Backtrack
        }
    }
    return false // No solution found with current board state
}
// --- End Sudoku Solver Logic ---

@Composable
fun SudokuBoardView(
    currentGrid: Array<IntArray>,
    initialGrid: Array<IntArray>, // Added initialGrid
    modifier: Modifier = Modifier,
    onCellClick: (row: Int, col: Int) -> Unit // New parameter
) {
    Box(
        modifier = modifier
            .aspectRatio(1f) // Keep the board square
            .drawBehind {
                val cellSize = size.width / 9f
                val lineStrokeWidthThin = 0.5.dp.toPx()
                val lineStrokeWidthThick = 2.dp.toPx()

                for (i in 0..9) {
                    val y = i * cellSize
                    drawLine(
                        color = Color.Black,
                        start = Offset(0f, y),
                        end = Offset(size.width, y),
                        strokeWidth = if (i % 3 == 0) lineStrokeWidthThick else lineStrokeWidthThin
                    )
                }
                for (j in 0..9) {
                    val x = j * cellSize
                    drawLine(
                        color = Color.Black,
                        start = Offset(x, 0f),
                        end = Offset(x, size.height),
                        strokeWidth = if (j % 3 == 0) lineStrokeWidthThick else lineStrokeWidthThin
                    )
                }
            }
    ) {
        Column(Modifier.fillMaxSize()) {
            currentGrid.forEachIndexed { rowIndex, rowArray -> // Use forEachIndexed for row index
                Row(
                    Modifier
                        .weight(1f)
                        .fillMaxWidth()
                ) {
                    rowArray.forEachIndexed { colIndex, cellValue -> // Use forEachIndexed for col index
                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight()
                                .clickable { onCellClick(rowIndex, colIndex) } // Made cell clickable
                        ) {
                            val initialValue = initialGrid.getOrNull(rowIndex)?.getOrNull(colIndex) ?: 0
                            val numberColor = if (initialValue == 0 && cellValue != 0) {
                                Color.Blue // Solved number
                            } else {
                                Color.Black // Initial number or empty
                            }
                            Text(
                                text = if (cellValue == 0) " " else cellValue.toString(),
                                fontSize = 18.sp,
                                color = numberColor // Apply conditional color
                            )
                        }
                    }
                }
            }
        }
    }
}

// New Composable function for the input dialog
@Composable
fun NumberInputDialog(
    currentValue: Int,
    onDismissRequest: () -> Unit,
    onConfirm: (newValue: Int) -> Unit
) {
    var textValue by remember { mutableStateOf(if (currentValue == 0) "" else currentValue.toString()) }
    val context = LocalContext.current

    AlertDialog(
        onDismissRequest = onDismissRequest,
        title = { Text("Enter Number (1-9)") },
        text = {
            TextField(
                value = textValue,
                onValueChange = { newValue ->
                    if (newValue.isEmpty() || (newValue.length == 1 && newValue.all { it.isDigit() })) {
                        textValue = newValue
                    }
                },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                label = { Text("0 or empty to clear") }
            )
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val enteredNumber = textValue.toIntOrNull()
                    when {
                        textValue.isEmpty() -> onConfirm(0) // Empty means clear
                        enteredNumber == null -> { // Should mostly be caught by onValueChange
                            Toast.makeText(context, "Invalid input", Toast.LENGTH_SHORT).show()
                            onDismissRequest() // Dismiss if truly invalid
                        }
                        enteredNumber in 0..9 -> onConfirm(enteredNumber)
                        else -> { // Number not in 0-9 range, also mostly caught
                            Toast.makeText(context, "Please enter a digit from 0 to 9", Toast.LENGTH_SHORT).show()
                            onDismissRequest()
                        }
                    }
                }
            ) {
                Text("Confirm")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismissRequest) {
                Text("Cancel")
            }
        }
    )
}


@Composable
fun MainScreen(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    var imageUri by remember { mutableStateOf<Uri?>(null) }
    var tempImageUriHolder by remember { mutableStateOf<Uri?>(null) }
    var sudokuGrid by remember { mutableStateOf(Array(9) { IntArray(9) }) }
    var initialSudokuGrid by remember { mutableStateOf(Array(9) { IntArray(9) }) } // Store the initial state of the grid

    var showNumberInputDialog by remember { mutableStateOf(false) }
    var selectedCellRow by remember { mutableIntStateOf(-1) }
    var selectedCellCol by remember { mutableIntStateOf(-1) }

    val cameraLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.TakePicture(),
        onResult = { success ->
            if (success) {
                tempImageUriHolder?.let { uri ->
                    imageUri = uri
                    Log.d("MainScreen", "Image captured successfully: $uri")
                    Toast.makeText(context, "Image Captured!", Toast.LENGTH_SHORT).show()
                    processImageForSudoku(context, uri,
                        onResult = { gridFromOcr ->
                            initialSudokuGrid = gridFromOcr.map { it.clone() }.toTypedArray()
                            sudokuGrid = gridFromOcr.map { it.clone() }.toTypedArray()
                        },
                        onError = { exception ->
                            Toast.makeText(context, "Error processing image: ${exception.message}", Toast.LENGTH_LONG).show()
                        }
                    )
                } ?: run {
                    Log.e("MainScreen", "tempImageUriHolder was null after camera success.")
                    Toast.makeText(context, "Error: No image URI found after capture.", Toast.LENGTH_LONG).show()
                }
            } else {
                Log.e("MainScreen", "Image capture failed or was cancelled.")
                Toast.makeText(context, "Image capture failed.", Toast.LENGTH_SHORT).show()
            }
        }
    )

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
        onResult = { isGranted ->
            if (isGranted) {
                Toast.makeText(context, "Camera permission granted", Toast.LENGTH_SHORT).show()
                val newImageFile = context.createImageFile()
                val newUriForCamera = FileProvider.getUriForFile(
                    Objects.requireNonNull(context),
                    "com.example.sudokumagic.fileprovider", newImageFile
                )
                tempImageUriHolder = newUriForCamera
                cameraLauncher.launch(newUriForCamera)
            } else {
                Toast.makeText(context, "Camera permission denied", Toast.LENGTH_SHORT).show()
            }
        }
    )

    Surface(
        modifier = modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Button(onClick = {
                when (PackageManager.PERMISSION_GRANTED) {
                    ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) -> {
                        val newImageFile = context.createImageFile()
                        val newUriForCamera = FileProvider.getUriForFile(
                            Objects.requireNonNull(context),
                            "com.example.sudokumagic.fileprovider", newImageFile
                        )
                        tempImageUriHolder = newUriForCamera
                        cameraLauncher.launch(newUriForCamera)
                    }
                    else -> {
                        permissionLauncher.launch(Manifest.permission.CAMERA)
                    }
                }
            }) {
                Text("Take Photo of Puzzle")
            }

            Spacer(modifier = Modifier.height(16.dp)) 

            Box(
                modifier = Modifier
                    .weight(1f, fill = false) 
                    .fillMaxWidth(0.8f)      
            ) {
                imageUri?.let {
                    AsyncImage(
                        model = it,
                        contentDescription = "Captured Sudoku Puzzle",
                        modifier = Modifier
                            .aspectRatio(1f, matchHeightConstraintsFirst = true) 
                            .align(Alignment.Center)
                    )
                } ?: Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text("No image captured yet.", modifier = Modifier.padding(16.dp))
                }
            }

            Spacer(modifier = Modifier.height(16.dp)) 

            Box(
                modifier = Modifier
                    .weight(1.2f, fill = false) 
                    .fillMaxWidth(0.9f)         
            ) {
                SudokuBoardView( 
                    currentGrid = sudokuGrid,
                    initialGrid = initialSudokuGrid,
                    modifier = Modifier.align(Alignment.Center),
                    onCellClick = { row, col ->
                        selectedCellRow = row
                        selectedCellCol = col
                        showNumberInputDialog = true
                        Log.d("MainScreen", "Cell clicked: row=$row, col=$col. Current val: ${sudokuGrid[row][col]}")
                    }
                )
            }
            
            if (showNumberInputDialog && selectedCellRow != -1 && selectedCellCol != -1) {
                NumberInputDialog(
                    currentValue = sudokuGrid[selectedCellRow][selectedCellCol],
                    onDismissRequest = {
                        showNumberInputDialog = false
                        selectedCellRow = -1 // Reset
                        selectedCellCol = -1 // Reset
                    },
                    onConfirm = { newValue ->
                        if (selectedCellRow != -1 && selectedCellCol != -1) {
                            val newSudokuGrid = sudokuGrid.map { it.clone() }.toTypedArray()
                            val newInitialSudokuGrid = initialSudokuGrid.map { it.clone() }.toTypedArray()

                            newSudokuGrid[selectedCellRow][selectedCellCol] = newValue
                            newInitialSudokuGrid[selectedCellRow][selectedCellCol] = newValue // Also update initial grid

                            sudokuGrid = newSudokuGrid
                            initialSudokuGrid = newInitialSudokuGrid
                        }
                        showNumberInputDialog = false
                        selectedCellRow = -1 // Reset
                        selectedCellCol = -1 // Reset
                    }
                )
            }

            Spacer(modifier = Modifier.weight(0.2f, fill = true)) 

            Row(
                modifier = Modifier.fillMaxWidth(0.9f), 
                horizontalArrangement = Arrangement.SpaceEvenly, 
                verticalAlignment = Alignment.CenterVertically
            ) {
                Button(
                    onClick = {
                        imageUri = null
                        val emptyGrid = Array(9) { IntArray(9) }
                        sudokuGrid = emptyGrid.map { it.clone() }.toTypedArray() 
                        initialSudokuGrid = emptyGrid.map { it.clone() }.toTypedArray() 
                        Toast.makeText(context, "Board cleared", Toast.LENGTH_SHORT).show()
                    },
                    modifier = Modifier.weight(1f) 
                ) {
                    Text("Clear Board")
                }

                Spacer(modifier = Modifier.width(16.dp)) 

                Button(
                    onClick = {
                        val boardCopy = sudokuGrid.map { it.clone() }.toTypedArray()
                        if (solveSudoku(boardCopy)) {
                            sudokuGrid = boardCopy 
                            Toast.makeText(context, "Puzzle Solved!", Toast.LENGTH_SHORT).show()
                        } else {
                            Toast.makeText(context, "No solution found.", Toast.LENGTH_SHORT).show()
                        }
                    },
                    modifier = Modifier.weight(1f) 
                ) {
                    Text("Solve Puzzle")
                }
            }
        }
    }
}

@Preview(showBackground = true)
@Composable
fun MainScreenPreview() {
    SudokuMagicTheme {
        MainScreen()
    }
}

@Preview(showBackground = true, name = "Sudoku Board Preview")
@Composable
fun SudokuBoardPreview() {
    SudokuMagicTheme {
        val sampleCurrentGrid = Array(9) { r -> IntArray(9) { c -> (r * 3 + c % 3 + 1 + (r/3)*3 + (c/3)) % 9 + 1 } }
        sampleCurrentGrid[0][0] = 0 
        sampleCurrentGrid[1][1] = 0

        val sampleInitialGrid = sampleCurrentGrid.map { it.clone() }.toTypedArray() 
        
        Box(modifier = Modifier.padding(16.dp)) {
            SudokuBoardView(
                currentGrid = sampleCurrentGrid,
                initialGrid = sampleInitialGrid, 
                Modifier.fillMaxWidth(),
                onCellClick = { r, c -> Log.d("Preview", "Clicked r$r c$c")} 
            )
        }
    }
}
