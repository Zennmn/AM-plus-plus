package io.github.proify.lyricon.amprovider.xposed

import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.LockedIsrcFallbackTask
import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.LocalizedRequest
import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.OriginalEntityRequest
import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.RequestPriority
import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.Companion.LOCALIZED_BATCH_DELAY_MS
import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.Companion.LOCALIZED_BATCH_SIZE
import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.Companion.MAX_BACKGROUND_LOCALIZED_BATCHES_RUNNING
import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.Companion.MAX_BACKGROUND_ORIGINAL_ENTITY_BATCHES_RUNNING
import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.Companion.MAX_LOCALIZED_BATCHES_RUNNING
import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.Companion.MAX_LOCKED_ISRC_FALLBACK_RUNNING
import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.Companion.MAX_ORIGINAL_ENTITY_BATCHES_RUNNING
import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.Companion.ORIGINAL_ENTITY_BATCH_DELAY_MS
import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.Companion.ORIGINAL_ENTITY_BATCH_SIZE
import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.Companion.canStartRequest
import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.Companion.higherPriority
import io.github.proify.lyricon.amprovider.xposed.AppleInternalCatalogResolver.Companion.selectNextRequestIndex

internal fun AppleInternalCatalogResolver.enqueueOriginalEntityRequest(request: OriginalEntityRequest) {
        val prioritized = request.copy(
            priority = currentRequestPriority(request.mediaId, request.priority),
        )
        val shouldSchedule = synchronized(originalEntityPending) {
            val existing = originalEntityPending[prioritized.requestKey]
            originalEntityPending[prioritized.requestKey] = if (existing == null) {
                prioritized
            } else {
                existing.copy(
                    priority = higherPriority(existing.priority, prioritized.priority),
                    callbacks = existing.callbacks + prioritized.callbacks,
                )
            }
            if (
                originalEntityBatchScheduled ||
                !canStartOriginalEntityBatchLocked()
            ) {
                false
            } else {
                originalEntityBatchScheduled = true
                true
            }
        }
        if (shouldSchedule) {
            mainHandler.postDelayed(::processOriginalEntityBatch, ORIGINAL_ENTITY_BATCH_DELAY_MS)
        }
    }


internal fun AppleInternalCatalogResolver.processOriginalEntityBatch() {
        val batch = synchronized(originalEntityPending) {
            originalEntityBatchScheduled = false
            if (
                originalEntityPending.isEmpty() ||
                !canStartOriginalEntityBatchLocked()
            ) return
            val pendingValues = originalEntityPending.values.toList()
            val first = pendingValues[
                selectNextRequestIndex(pendingValues.map(OriginalEntityRequest::priority))
                    ?: return
            ]
            val selected = mutableListOf<OriginalEntityRequest>()
            val selectedIds = linkedSetOf<String>()
            originalEntityPending.values.forEach { request ->
                if (
                    request.priority == first.priority &&
                    request.storefront == first.storefront &&
                    request.language == first.language &&
                    request.entityType == first.entityType
                ) {
                    val newIds = request.lookupIds.filterNot(selectedIds::contains)
                    if (
                        selected.isNotEmpty() &&
                        selectedIds.size + newIds.size > ORIGINAL_ENTITY_BATCH_SIZE
                    ) return@forEach
                    selected += request
                    selectedIds += request.lookupIds
                }
            }
            selected.forEach { originalEntityPending.remove(it.requestKey) }
            originalEntityBatchesRunning += 1
            if (first.priority == RequestPriority.BACKGROUND) {
                originalEntityBackgroundBatchesRunning += 1
            }
            selected
        }

        val first = batch.first()
        queryByConfiguredRegion(
            mediaIds = batch.flatMap(OriginalEntityRequest::lookupIds).distinct(),
            entityType = first.entityType,
            storefront = first.storefront,
            language = first.language,
        ) { response ->
            batch.forEach { request ->
                val result = directCatalogAlias(response, request.lookupIds, request.entityType)
                val alias = (result as? CatalogResult.Hit)?.value
                when (result) {
                    is CatalogResult.Hit -> persistentOriginalCache.put(request.directCacheKey, result.value)
                    is CatalogResult.Negative -> catalogMisses.put(request.requestKey, null, result)
                }
                request.callbacks.forEach { callback -> callback(alias) }
            }
            synchronized(originalEntityPending) {
                originalEntityBatchesRunning -= 1
                if (first.priority == RequestPriority.BACKGROUND) originalEntityBackgroundBatchesRunning -= 1
            }
            scheduleOriginalEntityBatchIfCapacity()
        }
        scheduleOriginalEntityBatchIfCapacity()
    }


internal fun AppleInternalCatalogResolver.scheduleOriginalEntityBatchIfCapacity() {
        val shouldSchedule = synchronized(originalEntityPending) {
            if (
                originalEntityPending.isEmpty() ||
                originalEntityBatchScheduled ||
                !canStartOriginalEntityBatchLocked()
            ) {
                false
            } else {
                originalEntityBatchScheduled = true
                true
            }
        }
        if (shouldSchedule) mainHandler.post(::processOriginalEntityBatch)
    }


internal fun AppleInternalCatalogResolver.canStartOriginalEntityBatchLocked(): Boolean {
        val nextPriority = originalEntityPending.values
            .maxByOrNull { request -> request.priority.ordinal }
            ?.priority
            ?: return false
        return canStartRequest(
            priority = nextPriority,
            totalRunning = originalEntityBatchesRunning,
            backgroundRunning = originalEntityBackgroundBatchesRunning,
            maxRunning = MAX_ORIGINAL_ENTITY_BATCHES_RUNNING,
            maxBackgroundRunning = MAX_BACKGROUND_ORIGINAL_ENTITY_BATCHES_RUNNING,
        )
    }


internal fun AppleInternalCatalogResolver.enqueueLocalizedRequest(request: LocalizedRequest) {
        val prioritized = request.copy(
            priority = currentRequestPriority(request.mediaId, request.priority),
        )
        val shouldSchedule = synchronized(localizedPending) {
            val existing = localizedPending[prioritized.requestKey]
            localizedPending[prioritized.requestKey] = if (existing == null) {
                prioritized
            } else {
                existing.copy(
                    priority = higherPriority(existing.priority, prioritized.priority),
                )
            }
            if (
                localizedBatchScheduled ||
                !canStartLocalizedBatchLocked()
            ) {
                false
            } else {
                localizedBatchScheduled = true
                true
            }
        }
        if (shouldSchedule) {
            mainHandler.postDelayed(::processLocalizedBatch, LOCALIZED_BATCH_DELAY_MS)
        }
    }


internal fun AppleInternalCatalogResolver.processLocalizedBatch() {
        val batch = synchronized(localizedPending) {
            localizedBatchScheduled = false
            if (
                localizedPending.isEmpty() ||
                !canStartLocalizedBatchLocked()
            ) return
            val pendingValues = localizedPending.values.toList()
            val first = pendingValues[
                selectNextRequestIndex(pendingValues.map(LocalizedRequest::priority))
                    ?: return
            ]
            val selected = mutableListOf<LocalizedRequest>()
            val selectedIds = linkedSetOf<String>()
            localizedPending.values.forEach { request ->
                if (
                    request.priority == first.priority &&
                    request.storefront == first.storefront &&
                    request.language == first.language &&
                    request.entityType == first.entityType
                ) {
                    val newIds = request.lookupIds.filterNot(selectedIds::contains)
                    if (selected.isNotEmpty() && selectedIds.size + newIds.size > LOCALIZED_BATCH_SIZE) {
                        return@forEach
                    }
                    selected += request
                    selectedIds += request.lookupIds
                }
            }
            selected.forEach { localizedPending.remove(it.requestKey) }
            localizedBatchesRunning += 1
            if (first.priority == RequestPriority.BACKGROUND) {
                localizedBackgroundBatchesRunning += 1
            }
            selected
        }

        val first = batch.first()
        queryByConfiguredRegion(
            mediaIds = batch.flatMap(LocalizedRequest::lookupIds).distinct(),
            entityType = first.entityType,
            storefront = first.storefront,
            language = first.language,
        ) { response ->
            batch.forEach { request ->
                val result = directCatalogAlias(response, request.lookupIds, request.entityType)
                if (result == CatalogResult.Missing && tryIsrcFallback(request)) return@forEach
                finishRegionalRequest(request, result, fromNetwork = true)
            }
            synchronized(localizedPending) {
                localizedBatchesRunning -= 1
                if (first.priority == RequestPriority.BACKGROUND) localizedBackgroundBatchesRunning -= 1
            }
            scheduleLocalizedBatchIfCapacity()
        }
        scheduleLocalizedBatchIfCapacity()
    }

internal fun AppleInternalCatalogResolver.enqueueLockedIsrcFallback(
    request: LocalizedRequest,
    start: (() -> Unit) -> Unit,
) {
    lockedIsrcFallbackPending += LockedIsrcFallbackTask(request, start)
    scheduleLockedIsrcFallbacks()
}

internal fun AppleInternalCatalogResolver.scheduleLockedIsrcFallbacks() {
    while (lockedIsrcFallbackRunning < MAX_LOCKED_ISRC_FALLBACK_RUNNING && lockedIsrcFallbackPending.isNotEmpty()) {
        val priorities = lockedIsrcFallbackPending.map { currentRequestPriority(it.request.mediaId, it.request.priority) }
        val task = lockedIsrcFallbackPending.removeAt(requireNotNull(selectNextRequestIndex(priorities)))
        lockedIsrcFallbackRunning += 1
        task.start {
            lockedIsrcFallbackRunning -= 1
            scheduleLockedIsrcFallbacks()
        }
    }
}

internal fun AppleInternalCatalogResolver.scheduleLocalizedBatchIfCapacity() {
        val shouldSchedule = synchronized(localizedPending) {
            if (
                localizedPending.isEmpty() ||
                localizedBatchScheduled ||
                !canStartLocalizedBatchLocked()
            ) {
                false
            } else {
                localizedBatchScheduled = true
                true
            }
        }
        if (shouldSchedule) mainHandler.post(::processLocalizedBatch)
    }


internal fun AppleInternalCatalogResolver.canStartLocalizedBatchLocked(): Boolean {
        val nextPriority = localizedPending.values
            .maxByOrNull { request -> request.priority.ordinal }
            ?.priority
            ?: return false
        return canStartRequest(
            priority = nextPriority,
            totalRunning = localizedBatchesRunning,
            backgroundRunning = localizedBackgroundBatchesRunning,
            maxRunning = MAX_LOCALIZED_BATCHES_RUNNING,
            maxBackgroundRunning = MAX_BACKGROUND_LOCALIZED_BATCHES_RUNNING,
        )
    }


internal fun AppleInternalCatalogResolver.rememberRequestPriority(mediaId: String, priority: RequestPriority) {
        val normalizedId = mediaId.trim()
        if (normalizedId.isEmpty()) return
        synchronized(requestPriorityByMediaId) {
            requestPriorityByMediaId[normalizedId] = higherPriority(
                requestPriorityByMediaId[normalizedId] ?: RequestPriority.BACKGROUND,
                priority,
            )
        }
    }


internal fun AppleInternalCatalogResolver.currentRequestPriority(
        mediaId: String,
        fallback: RequestPriority,
    ): RequestPriority = synchronized(requestPriorityByMediaId) {
        higherPriority(requestPriorityByMediaId[mediaId.trim()] ?: fallback, fallback)
    }
