package dev.pocketworkbench

import android.app.Application
import dev.pocketworkbench.data.WorkbenchRepository

class WorkbenchApp : Application() {
    val repository by lazy { WorkbenchRepository(this) }
}
