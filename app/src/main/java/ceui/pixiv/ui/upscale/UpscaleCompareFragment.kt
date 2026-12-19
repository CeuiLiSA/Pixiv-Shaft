package ceui.pixiv.ui.upscale

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import ceui.lisa.R
import ceui.pixiv.ui.common.saveImageToGallery
import ceui.pixiv.ui.common.setupZoomSync
import ceui.pixiv.utils.loadZoomImage
import com.bumptech.glide.Glide
import com.github.panpf.zoomimage.GlideZoomImageView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class UpscaleCompareFragment : Fragment() {

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        return inflater.inflate(R.layout.fragment_upscale_compare, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        // Hide status bar + navigation bar for immersive compare
        activity?.window?.let { window ->
            WindowCompat.setDecorFitsSystemWindows(window, false)
            WindowInsetsControllerCompat(window, window.decorView).apply {
                hide(WindowInsetsCompat.Type.systemBars())
                systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        }

        val upscaledPath = arguments?.getString(KEY_UPSCALED) ?: return
        val originalPath = arguments?.getString(KEY_ORIGINAL) ?: return

        val imageOriginal = view.findViewById<GlideZoomImageView>(R.id.image_original)
        val imageEnhanced = view.findViewById<GlideZoomImageView>(R.id.image_enhanced)

        val glide = Glide.with(this)
        imageOriginal.loadZoomImage(File(originalPath), requestManager = glide)
        imageEnhanced.loadZoomImage(File(upscaledPath), requestManager = glide)

        view.findViewById<TextView>(R.id.save_original).setOnClickListener {
            val appContext = requireContext().applicationContext
            val file = File(originalPath)
            viewLifecycleOwner.lifecycleScope.launch {
                withContext(Dispatchers.IO) {
                    if (file.exists()) {
                        saveImageToGallery(appContext, file, "original_${System.currentTimeMillis()}.png")
                    }
                }
            }
        }

        view.findViewById<TextView>(R.id.save_enhanced).setOnClickListener {
            val appContext = requireContext().applicationContext
            val file = File(upscaledPath)
            viewLifecycleOwner.lifecycleScope.launch {
                withContext(Dispatchers.IO) {
                    if (file.exists()) {
                        saveImageToGallery(appContext, file, "upscaled_${System.currentTimeMillis()}.png")
                    }
                }
            }
        }

        setupZoomSync(viewLifecycleOwner, imageOriginal, imageEnhanced)
    }

    companion object {
        const val KEY_UPSCALED = "upscaled_path"
        const val KEY_ORIGINAL = "original_path"

        @JvmStatic
        fun newInstance(upscaledPath: String, originalPath: String): UpscaleCompareFragment {
            return UpscaleCompareFragment().apply {
                arguments = Bundle().apply {
                    putString(KEY_UPSCALED, upscaledPath)
                    putString(KEY_ORIGINAL, originalPath)
                }
            }
        }
    }
}
