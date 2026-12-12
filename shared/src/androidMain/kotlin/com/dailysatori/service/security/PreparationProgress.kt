package com.dailysatori.service.security

/** Branches are discovered as we open the database. Count finished operations, not estimated time. */
enum class PreparationStep {
    CHECK_SOURCE, SNAPSHOT, COPY, MIGRATE, VERIFY_COPY, COMPARE_COPY, COMPARE_SOURCE,
    STAGE_INSTALL, INSTALL_FILES, VERIFY_INSTALLED, ROLLBACK,
    CREATE_ENCRYPTED, ENCRYPT_COPY, CONVERT_FIELDS, CHECK_BACKUP, RESTORE_FILES, OPEN_APP,
}

/** A settled rollback has no operation in flight, including when startup subsequently fails. */
data class PreparationProgress(val current: PreparationStep?, val completed: List<PreparationStep>) {
    val rolledBack: Boolean get() = current == null && completed.lastOrNull() == PreparationStep.ROLLBACK
    // Only in-place upgrades start directly at MIGRATE; retain this distinction through OPEN_APP.
    val inPlaceUpgrade: Boolean get() = (completed.firstOrNull() ?: current) == PreparationStep.MIGRATE
}

/** Confined to one bootstrap attempt and its initialization lock. Never includes paths or data. */
internal class PreparationReporter(private val publish: (PreparationProgress) -> Unit = {}) {
    private var completed = emptyList<PreparationStep>()
    var started = false
        private set

    fun start(step: PreparationStep) {
        started = true
        publish(PreparationProgress(step, completed))
    }

    fun <T> rollback(work: () -> T): T = run(PreparationStep.ROLLBACK, work).also {
        publish(PreparationProgress(null, completed))
    }

    fun <T> run(step: PreparationStep, work: () -> T): T {
        start(step)
        return work().also { completed = completed + step }
    }
}
