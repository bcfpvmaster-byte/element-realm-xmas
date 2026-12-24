package com.elementrealm.xmas.k4m8q2w7.game

import android.util.Log
import com.pico.spatial.core.ecs.Entity
import com.pico.spatial.core.ecs.ModelComponent
import com.pico.spatial.core.ecs.ModelEntity
import com.pico.spatial.core.ecs.TransformComponent
import com.pico.spatial.core.ecs.resource.BlendingMode
import com.pico.spatial.core.ecs.resource.MaterialCullingMode
import com.pico.spatial.core.ecs.resource.MeshResource
import com.pico.spatial.core.ecs.resource.PolygonFillMode
import com.pico.spatial.core.ecs.resource.Resource
import com.pico.spatial.core.ecs.resource.UnlitMaterial
import com.pico.spatial.core.math.Color4
import com.pico.spatial.core.math.Quat
import com.pico.spatial.core.math.Vector3
import com.pico.spatial.sense.base.AnchorUpdate
import com.pico.spatial.sense.base.SemanticLabelType
import com.pico.spatial.sense.base.TrackingState
import com.pico.spatial.sense.mesh.MeshAnchor
import com.pico.spatial.sense.mesh.MeshTrackingManager
import com.pico.spatial.sense.plane.PlaneAnchor
import com.pico.spatial.sense.plane.PlaneOrientation
import com.pico.spatial.sense.plane.PlaneTrackingManager
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

enum class SurfaceKind(val label: String) {
    FLOOR("真实地面"),
    WALL("真实墙面"),
    CEILING("真实天花板"),
    ELEVATED("桌面/台面"),
}

data class PhysicalSurface(
    val uuid: UUID,
    val kind: SurfaceKind,
    val label: String,
    val center: Vector3,
    val normal: Vector3,
    val anchorPos: Vector3,
    val anchorRot: Quat,
    val axisX: Vector3,
    val axisY: Vector3,
    val axisZ: Vector3,
    val minL: Vector3,
    val maxL: Vector3,
    val area: Float,
) {
    val widthSpan: Float get() = maxL.x - minL.x
    val heightSpan: Float get() = maxL.z - minL.z

    fun containsWorldPoint(p: Vector3, pad: Float = 0.1f): Boolean {
        val d = p - anchorPos
        val lx = Vector3.dot(d, axisX)
        val ly = Vector3.dot(d, axisY)
        val lz = Vector3.dot(d, axisZ)
        return lx >= minL.x - pad && lx <= maxL.x + pad &&
            ly >= minL.y - pad && ly <= maxL.y + pad &&
            lz >= minL.z - pad && lz <= maxL.z + pad
    }

    /** 将期望点投影到真实表面上，并收拢到该平面的实际边界内部。 */
    fun clampPointOnSurface(p: Vector3, margin: Float = 0.28f, lift: Float = 0.016f): Vector3 {
        val d = p - anchorPos
        val lx = Vector3.dot(d, axisX).coerceIn(minL.x + margin, maxL.x - margin)
        val ly = Vector3.dot(d, axisY).coerceIn(minL.y + margin, maxL.y - margin)
        val lz = Vector3.dot(d, axisZ).coerceIn(minL.z + margin, maxL.z - margin)
        return anchorPos + axisX * lx + axisY * ly + axisZ * lz + normal * lift
    }

    fun maxRadiusInside(p: Vector3): Float {
        val d = p - anchorPos
        val lx = Vector3.dot(d, axisX)
        val ly = Vector3.dot(d, axisY)
        val lz = Vector3.dot(d, axisZ)
        val dx = min(lx - minL.x, maxL.x - lx)
        val dy = min(ly - minL.y, maxL.y - ly)
        val dz = min(lz - minL.z, maxL.z - lz)
        // 三个局部轴里厚度轴间隔很小，取最大的两个跨度做内接半径
        val arr = floatArrayOf(max(0.1f, dx), max(0.1f, dy), max(0.1f, dz)).sortedDescending()
        return min(arr[0], arr[1]).coerceIn(0.22f, 1.25f)
    }
}

data class RayHit(
    val point: Vector3,
    val normal: Vector3,
    val surface: PhysicalSurface,
    val distance: Float,
)

class PhysicalSpace(private val worldRoot: Entity) {
    companion object {
        private const val TAG = "PhysicalSpace"
    }

    private val planeAnchors = ConcurrentHashMap<UUID, PlaneAnchor>()
    private val meshAnchors = ConcurrentHashMap<UUID, MeshAnchor>()
    @Volatile var planePermitted = false
        private set
    @Volatile var meshPermitted = false
        private set
    @Volatile var trackingStarted = false
        private set
    @Volatile var lastError: String? = null
        private set

    var surfaces: List<PhysicalSurface> = emptyList()
        private set
    var floorY: Float = 0f
        private set
    var ceilingY: Float = 2.6f
        private set
    var surfacesDirty = true

    var wireframeOn = true
    var overlayBoost = 0f

    private val planeEntities = HashMap<UUID, ModelEntity>()
    private val meshEntities = HashMap<UUID, ModelEntity>()
    private val loadingUuids = HashSet<UUID>()
    private val meshReloadAt = HashMap<UUID, Long>()
    private var scope: kotlinx.coroutines.CoroutineScope? = null
    private var planeJob: kotlinx.coroutines.Job? = null
    private var meshJob: kotlinx.coroutines.Job? = null
    private var planeLoadJob: kotlinx.coroutines.Job? = null
    private var meshLoadJob: kotlinx.coroutines.Job? = null
    private var disposed = false
    private var syncTimer = 0f
    private var surfaceTimer = 0f
    private var lastHmdPos = Vector3(0f, 1.6f, 0f)

    private fun <T : Resource> T.gl(): T {
        toGlobal()
        return this
    }

    private val planeLineMat by lazy {
        UnlitMaterial.create(BlendingMode.TRANSPARENT).gl().apply {
            setBaseColor(Color4.fromSRGBHex("#38D9FF"))
            setPolygonFillMode(PolygonFillMode.LINE)
            setOpacity(0.22f)
            setCullingMode(MaterialCullingMode.NONE)
        }
    }
    private val meshLineMat by lazy {
        UnlitMaterial.create(BlendingMode.TRANSPARENT).gl().apply {
            setBaseColor(Color4.fromSRGBHex("#9A6BFF"))
            setPolygonFillMode(PolygonFillMode.LINE)
            setOpacity(0.16f)
            setCullingMode(MaterialCullingMode.NONE)
        }
    }

    fun start(scope: kotlinx.coroutines.CoroutineScope) {
        this.scope = scope
        // 先订阅增量事件，再 start，最后 loadAllAnchors 补齐快照（官方推荐顺序）
        planeJob = scope.launch(kotlinx.coroutines.Dispatchers.Main) {
            try {
                PlaneTrackingManager.anchorUpdates().collect { u: AnchorUpdate<PlaneAnchor> ->
                    try {
                        when (u.event) {
                            AnchorUpdate.Event.ADDED, AnchorUpdate.Event.UPDATED, AnchorUpdate.Event.LOADED -> planeAnchors[u.anchor.anchorUUID] = u.anchor
                            AnchorUpdate.Event.REMOVED -> planeAnchors.remove(u.anchor.anchorUUID)
                            else -> Unit
                        }
                        surfacesDirty = true
                    } catch (_: Throwable) {}
                }
            } catch (t: Throwable) {
                Log.w(TAG, "plane flow error", t)
                lastError = "平面流异常"
            }
        }
        meshJob = scope.launch(kotlinx.coroutines.Dispatchers.Main) {
            try {
                MeshTrackingManager.anchorUpdates().collect { u: AnchorUpdate<MeshAnchor> ->
                    try {
                        when (u.event) {
                            AnchorUpdate.Event.ADDED, AnchorUpdate.Event.UPDATED, AnchorUpdate.Event.LOADED -> meshAnchors[u.anchor.anchorUUID] = u.anchor
                            AnchorUpdate.Event.REMOVED -> meshAnchors.remove(u.anchor.anchorUUID)
                            else -> Unit
                        }
                    } catch (_: Throwable) {}
                }
            } catch (t: Throwable) {
                Log.w(TAG, "mesh flow error", t)
            }
        }
        try {
            PlaneTrackingManager.start()
            MeshTrackingManager.start()
            trackingStarted = true
        } catch (t: Throwable) {
            Log.w(TAG, "tracking start failed", t)
            lastError = t.javaClass.simpleName
        }
        planeLoadJob = scope.launch {
            try {
                if (PlaneTrackingManager.state == TrackingState.RUNNING) {
                    val all = PlaneTrackingManager.loadAllAnchors()
                    for (a in all) planeAnchors[a.anchorUUID] = a
                    planePermitted = all.isNotEmpty() || lastError == null
                    surfacesDirty = true
                    Log.i(TAG, "loaded planes=${all.size}")
                }
            } catch (t: Throwable) {
                Log.w(TAG, "loadAllPlanes failed", t)
                lastError = "无空间数据权限/服务"
            }
            try {
                if (MeshTrackingManager.state == TrackingState.RUNNING) {
                    val all = MeshTrackingManager.loadAllAnchors()
                    for (a in all) meshAnchors[a.anchorUUID] = a
                    meshPermitted = true
                    Log.i(TAG, "loaded meshes=${all.size}")
                }
            } catch (t: Throwable) {
                Log.w(TAG, "loadAllMeshes failed", t)
            }
        }
    }

    fun tick(dt: Float, hmdPos: Vector3) {
        if (disposed) return
        lastHmdPos = hmdPos
        syncTimer += dt
        surfaceTimer += dt
        if (surfaceTimer >= 0.45f || surfacesDirty) {
            surfaceTimer = 0f
            rebuildSurfaces()
            surfacesDirty = false
        }
        if (syncTimer >= 0.55f) {
            syncTimer = 0f
            syncOverlays()
        }
        // 实时同步已建线框实体的位姿（地面/墙面移动时紧密跟随）
        val planeMatOpacity = (if (wireframeOn) 0.2f else 0f) + overlayBoost * 0.28f
        val meshMatOpacity = (if (wireframeOn) 0.13f else 0f) + overlayBoost * 0.32f
        try {
            planeLineMat.setOpacity(planeMatOpacity.coerceIn(0f, 0.62f))
            meshLineMat.setOpacity(meshMatOpacity.coerceIn(0f, 0.6f))
        } catch (_: Throwable) {}

        for ((id, ent) in planeEntities) {
            val a = planeAnchors[id]
            ent.enabled = wireframeOn || overlayBoost > 0.02f
            if (a != null) applyAnchorTransform(ent, a.transform.position, a.transform.rotation.toQuat())
        }
        for ((id, ent) in meshEntities) {
            val a = meshAnchors[id]
            ent.enabled = wireframeOn || overlayBoost > 0.02f
            if (a != null) applyAnchorTransform(ent, a.transform.position, a.transform.rotation.toQuat())
        }
    }

    private fun applyAnchorTransform(ent: ModelEntity, stagePos: Vector3, stageQuat: Quat) {
        try {
            val p = worldRoot.convertPositionFrom(stagePos, null)
            val q = worldRoot.convertRotationFrom(stageQuat, null)
            ent.components[TransformComponent::class.java]?.apply {
                position = p
                quaternion = q
            }
        } catch (_: Throwable) {}
    }

    private fun syncOverlays() {
        val now = System.currentTimeMillis()
        // 移除已失效锚点
        val itP = planeEntities.entries.iterator()
        while (itP.hasNext()) {
            val e = itP.next()
            if (!planeAnchors.containsKey(e.key)) {
                try { e.value.destroy() } catch (_: Throwable) {}
                meshReloadAt.remove(e.key)
                itP.remove()
            }
        }
        val itM = meshEntities.entries.iterator()
        while (itM.hasNext()) {
            val e = itM.next()
            if (!meshAnchors.containsKey(e.key)) {
                try { e.value.destroy() } catch (_: Throwable) {}
                meshReloadAt.remove(e.key)
                itM.remove()
            }
        }
        val scope = this.scope ?: return
        for (id in planeAnchors.keys) {
            if (!planeEntities.containsKey(id) && !loadingUuids.contains(id)) {
                loadingUuids.add(id)
                scope.launch {
                    val mesh = loadAnchorMesh(id)
                    loadingUuids.remove(id)
                    val anchor = planeAnchors[id]
                    if (disposed || mesh == null || anchor == null) {
                        if (mesh != null) try { mesh.close() } catch (_: Throwable) {}
                        return@launch
                    }
                    try {
                        val ent = ModelEntity(mesh, planeLineMat)
                        ent.setParent(worldRoot)
                        applyAnchorTransform(ent, anchor.transform.position, anchor.transform.rotation.toQuat())
                        ent.enabled = wireframeOn
                        planeEntities[id] = ent
                        meshReloadAt[id] = System.currentTimeMillis()
                    } catch (t: Throwable) {
                        Log.w(TAG, "create plane overlay failed", t)
                    }
                }
            } else if (planeEntities.containsKey(id)) {
                val last = meshReloadAt[id] ?: 0L
                if (now - last > 5000L) {
                    meshReloadAt[id] = now
                    scope.launch {
                        val mesh = loadAnchorMesh(id) ?: return@launch
                        val ent = planeEntities[id]
                        if (!disposed && ent != null && planeAnchors.containsKey(id)) {
                            try {
                                ent.components.get<ModelComponent>()?.let { mc ->
                                    val old = mc.mesh
                                    mc.mesh = mesh
                                    if (old !== mesh) try { old.close() } catch (_: Throwable) {}
                                }
                            } catch (_: Throwable) {}
                        } else {
                            try { mesh.close() } catch (_: Throwable) {}
                        }
                    }
                }
            }
        }
        // 空间网格只挑体积适中的锚点做紫色细线描边，避免过多面片影响帧率
        var meshCount = 0
        for (id in meshAnchors.keys) {
            if (!meshEntities.containsKey(id) && !loadingUuids.contains(id)) {
                if (meshCount > 40) break
                meshCount++
                loadingUuids.add(id)
                scope.launch {
                    val mesh = loadAnchorMesh(id)
                    loadingUuids.remove(id)
                    val anchor = meshAnchors[id]
                    if (disposed || mesh == null || anchor == null) {
                        if (mesh != null) try { mesh.close() } catch (_: Throwable) {}
                        return@launch
                    }
                    try {
                        val ent = ModelEntity(mesh, meshLineMat)
                        ent.setParent(worldRoot)
                        applyAnchorTransform(ent, anchor.transform.position, anchor.transform.rotation.toQuat())
                        ent.enabled = wireframeOn
                        meshEntities[id] = ent
                    } catch (t: Throwable) {
                        Log.w(TAG, "create mesh overlay failed", t)
                    }
                }
            }
        }
    }

    private suspend fun loadAnchorMesh(id: UUID): MeshResource? {
        return kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            try {
                MeshResource.loadFromMeshAnchor(id)
            } catch (t: Throwable) {
                Log.w(TAG, "loadFromMeshAnchor failed for $id", t)
                null
            }
        }
    }

    private fun rebuildSurfaces() {
        val hmd = lastHmdPos
        val list = ArrayList<PhysicalSurface>()
        var floorBest: PhysicalSurface? = null
        var ceilBest: PhysicalSurface? = null
        for (a in planeAnchors.values) {
            try {
                val anchorPos = worldRoot.convertPositionFrom(a.transform.position, null)
                val anchorRot = worldRoot.convertRotationFrom(a.transform.rotation.toQuat(), null)
                val verts = a.vertices
                if (verts.isEmpty()) continue
                var minX = Float.MAX_VALUE; var minY = Float.MAX_VALUE; var minZ = Float.MAX_VALUE
                var maxX = -Float.MAX_VALUE; var maxY = -Float.MAX_VALUE; var maxZ = -Float.MAX_VALUE
                for (v in verts) {
                    if (v.x < minX) minX = v.x; if (v.x > maxX) maxX = v.x
                    if (v.y < minY) minY = v.y; if (v.y > maxY) maxY = v.y
                    if (v.z < minZ) minZ = v.z; if (v.z > maxZ) maxZ = v.z
                }
                val ex = maxX - minX; val ey = maxY - minY; val ez = maxZ - minZ
                // 平面局部坐标中厚度最小的轴即法线轴
                var localNormal = when {
                    ex <= ey && ex <= ez -> Vector3(1f, 0f, 0f)
                    ey <= ex && ey <= ez -> Vector3(0f, 1f, 0f)
                    else -> Vector3(0f, 0f, 1f)
                }
                // Newell 法校正方向符号
                var nx = 0f; var ny = 0f; var nz = 0f
                for (i in verts.indices) {
                    val v1 = verts[i]
                    val v2 = verts[(i + 1) % verts.size]
                    nx += (v1.y - v2.y) * (v1.z + v2.z)
                    ny += (v1.z - v2.z) * (v1.x + v2.x)
                    nz += (v1.x - v2.x) * (v1.y + v2.y)
                }
                val newell = Vector3(nx, ny, nz)
                if (Vector3.dot(newell, localNormal) < 0f) localNormal = localNormal * -1f

                val axisX = anchorRot.rotateVector(Vector3(1f, 0f, 0f)).normalize()
                val axisY = anchorRot.rotateVector(Vector3(0f, 1f, 0f)).normalize()
                val axisZ = anchorRot.rotateVector(Vector3(0f, 0f, 1f)).normalize()
                var normal = anchorRot.rotateVector(localNormal).normalize()
                val centerLocal = Vector3((minX + maxX) * 0.5f, (minY + maxY) * 0.5f, (minZ + maxZ) * 0.5f)
                val center = anchorPos + axisX * centerLocal.x + axisY * centerLocal.y + axisZ * centerLocal.z

                val sem = a.semantics
                val orient = a.planeOrientation
                val kind: SurfaceKind = (when {
                    sem == SemanticLabelType.FLOOR -> SurfaceKind.FLOOR
                    sem == SemanticLabelType.CEILING -> SurfaceKind.CEILING
                    sem == SemanticLabelType.WALL -> SurfaceKind.WALL
                    orient == PlaneOrientation.VERTICAL -> SurfaceKind.WALL
                    orient == PlaneOrientation.HORIZONTAL_UPWARD -> {
                        if (center.y < hmd.y - 0.65f) SurfaceKind.FLOOR else SurfaceKind.ELEVATED
                    }
                    abs(localNormal.y) > 0.72f -> {
                        if (abs(normal.y) > 0.72f && center.y < hmd.y - 0.65f) SurfaceKind.FLOOR else if (abs(normal.y) > 0.72f) SurfaceKind.ELEVATED else SurfaceKind.WALL
                    }
                    orient == PlaneOrientation.HORIZONTAL_DOWNWARD -> SurfaceKind.CEILING
                    else -> null
                } ?: continue)

                // 法线方向统一指向房间/用户一侧，特效沿法线长出时不会插进墙体地板内部
                normal = when (kind) {
                    SurfaceKind.FLOOR, SurfaceKind.ELEVATED -> if (normal.y < 0f) normal * -1f else normal
                    SurfaceKind.CEILING -> if (normal.y > 0f) normal * -1f else normal
                    SurfaceKind.WALL -> if (Vector3.dot(normal, hmd - center) < 0f) normal * -1f else normal
                }

                val label = when {
                    sem == SemanticLabelType.FLOOR -> "真实地面"
                    sem == SemanticLabelType.CEILING -> "真实天花板"
                    sem == SemanticLabelType.WALL -> "真实墙面"
                    sem == SemanticLabelType.DOOR -> "门体平面"
                    sem == SemanticLabelType.WINDOW -> "窗户平面"
                    sem == SemanticLabelType.TABLE -> "桌面平面"
                    sem == SemanticLabelType.SOFA -> "沙发平面"
                    sem == SemanticLabelType.CABINET || sem == SemanticLabelType.BED -> "家具平面"
                    kind == SurfaceKind.WALL -> "真实立面"
                    else -> kind.label
                }
                val spans = listOf(ex, ey, ez).sortedDescending()
                val area = spans[0] * spans[1]
                val surf = PhysicalSurface(
                    uuid = a.anchorUUID,
                    kind = kind,
                    label = label,
                    center = center,
                    normal = normal,
                    anchorPos = anchorPos,
                    anchorRot = anchorRot,
                    axisX = axisX,
                    axisY = axisY,
                    axisZ = axisZ,
                    minL = Vector3(minX, minY, minZ),
                    maxL = Vector3(maxX, maxY, maxZ),
                    area = area,
                )
                list.add(surf)
                if (kind == SurfaceKind.FLOOR) {
                    if (floorBest == null || surf.area > floorBest.area) floorBest = surf
                }
                if (kind == SurfaceKind.CEILING) {
                    if (ceilBest == null || center.y < ceilBest!!.center.y) ceilBest = surf
                }
            } catch (t: Throwable) {
                Log.w(TAG, "build surface failed", t)
            }
        }
        surfaces = list
        if (floorBest != null) {
            floorY = floorBest!!.center.y
        } else if (abs(hmd.y) > 0.3f) {
            floorY = hmd.y - 1.55f
        }
        ceilingY = ceilBest?.center?.y ?: (floorY + 2.62f)
    }

    fun raycast(origin: Vector3, dir: Vector3, maxDist: Float, minDist: Float = 0.35f): RayHit? {
        val d = if (dir.length() > 1e-5f) dir.normalize() else return null
        var best: RayHit? = null
        for (s in surfaces) {
            val denom = Vector3.dot(d, s.normal)
            if (abs(denom) < 0.08f) continue
            val t = Vector3.dot(s.center - origin, s.normal) / denom
            if (t < minDist || t > maxDist) continue
            val p = origin + d * t
            if (s.containsWorldPoint(p, pad = 0.09f)) {
                val facingNormal = if (denom > 0f) s.normal * -1f else s.normal
                if (best == null || t < best!!.distance) {
                    best = RayHit(p, facingNormal, s, t)
                }
            }
        }
        return best
    }

    fun stopAndDestroy() {
        disposed = true
        try { planeJob?.cancel() } catch (_: Throwable) {}
        try { meshJob?.cancel() } catch (_: Throwable) {}
        try { planeLoadJob?.cancel() } catch (_: Throwable) {}
        try { meshLoadJob?.cancel() } catch (_: Throwable) {}
        try { PlaneTrackingManager.stop() } catch (_: Throwable) {}
        try { MeshTrackingManager.stop() } catch (_: Throwable) {}
        for (e in planeEntities.values) try { e.destroy() } catch (_: Throwable) {}
        for (e in meshEntities.values) try { e.destroy() } catch (_: Throwable) {}
        planeEntities.clear()
        meshEntities.clear()
    }
}
