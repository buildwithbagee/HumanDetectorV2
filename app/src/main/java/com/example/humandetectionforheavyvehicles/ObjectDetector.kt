package com.example.humandetectionforheavyvehicles

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.support.common.FileUtil
import org.tensorflow.lite.support.common.ops.NormalizeOp
import org.tensorflow.lite.support.image.ImageProcessor
import org.tensorflow.lite.support.image.TensorImage
import org.tensorflow.lite.support.image.ops.ResizeOp
import org.tensorflow.lite.support.tensorbuffer.TensorBuffer
import java.io.IOException
import java.nio.ByteBuffer

// Rewritten with the logic from your asset file and adapted for compatibility
class ObjectDetector(context: Context, modelPath: String) {

    private var interpreter: Interpreter
    private val imageProcessor: ImageProcessor
    private val tensorImage: TensorImage

    init {
        val model: ByteBuffer = try {
            FileUtil.loadMappedFile(context, modelPath)
        } catch (e: IOException) {
            Log.e("ObjectDetector", "Error loading model", e)
            throw e
        }
        interpreter = Interpreter(model, Interpreter.Options())

        val inputTensor = interpreter.getInputTensor(0)
        val modelInputWidth = inputTensor.shape()[1]
        val modelInputHeight = inputTensor.shape()[2]
        tensorImage = TensorImage(inputTensor.dataType())

        imageProcessor = ImageProcessor.Builder()
            .add(ResizeOp(modelInputHeight, modelInputWidth, ResizeOp.ResizeMethod.BILINEAR))
            .add(NormalizeOp(0f, 1f))
            .build()
    }

    // This method signature matches what MainActivity is calling
    fun detect(bitmap: Bitmap): Boolean {
        tensorImage.load(bitmap)
        val processedImage = imageProcessor.process(tensorImage)
        val imageBuffer = processedImage.buffer

        val outputTensor = interpreter.getOutputTensor(0)
        val outputBuffer = TensorBuffer.createFixedSize(outputTensor.shape(), outputTensor.dataType())

        interpreter.run(imageBuffer, outputBuffer.buffer.rewind())

        return postProcess(outputBuffer)
    }

    private fun postProcess(outputBuffer: TensorBuffer): Boolean {
        val outputArray = outputBuffer.floatArray
        val shape: IntArray = outputBuffer.shape

        val numFeatures = shape[1]
        val numPredictions = shape[2]

        val confidenceThreshold = 0.35f 
        val personClassIndex = 0
        var humanDetected = false

        for (i in 0 until numPredictions) {
            var maxClassConfidence = 0f
            var bestClassIndex = -1

            for (classIdx in 0 until 80) { // Assuming 80 COCO classes
                val confidence = outputArray[(4 + classIdx) * numPredictions + i]
                if (confidence > maxClassConfidence) {
                    maxClassConfidence = confidence
                    bestClassIndex = classIdx
                }
            }

            if (bestClassIndex == personClassIndex && maxClassConfidence >= confidenceThreshold) {
                humanDetected = true
                break 
            }
        }

        Log.d("ObjectDetector", "Detection Result: $humanDetected (Threshold: $confidenceThreshold)")
        return humanDetected
    }

    // Added the required close() method
    fun close() {
        interpreter.close()
    }
}
