package com.elementrealm.xmas.k4m8q2w7.game

import com.pico.spatial.core.container.SpatialViewContent
import com.pico.spatial.core.ecs.AccessibilityComponent
import com.pico.spatial.core.ecs.CollisionComponent
import com.pico.spatial.core.ecs.Entity
import com.pico.spatial.core.ecs.InteractableComponent
import com.pico.spatial.core.ecs.resource.PhysicsMaterialResource
import com.pico.spatial.core.ecs.resource.ShapeResource
import com.pico.spatial.ui.foundation.content.setAccessibilityActions

private const val SEMANTIC_FIRE_CORE = "scene.realm_fire_core"
private const val SEMANTIC_ICE_CORE = "scene.realm_ice_core"
private const val SEMANTIC_PRISM = "scene.realm_astral_prism"

object CrystalAccessibility {
    fun bindFireCore(content: SpatialViewContent, body: Entity, onPurify: () -> Unit) {
        attachCrystalCollider(body)
        body.components.set(
            AccessibilityComponent(label = "现实地面烈焰魔核", value = "锚定在真实平面上的火元素，弱点为霜寒冰球").apply {
                isAccessibilityElement = true
            }
        )
        content.setAccessibilityActions(entity = body, semanticId = SEMANTIC_FIRE_CORE) {
            onClick(label = "发射冰球净化烈焰魔核") {
                onPurify()
                true
            }
        }
    }

    fun bindIceCore(content: SpatialViewContent, body: Entity, onPurify: () -> Unit) {
        attachCrystalCollider(body)
        body.components.set(
            AccessibilityComponent(label = "真实墙面极寒霜核", value = "贴合真实墙面的冰元素，弱点为烈焰火球").apply {
                isAccessibilityElement = true
            }
        )
        content.setAccessibilityActions(entity = body, semanticId = SEMANTIC_ICE_CORE) {
            onClick(label = "发射火球净化极寒霜核") {
                onPurify()
                true
            }
        }
    }

    fun bindPrism(content: SpatialViewContent, body: Entity, onPurify: () -> Unit) {
        attachCrystalCollider(body)
        body.components.set(
            AccessibilityComponent(label = "空间星界棱镜", value = "融合秘法核心，点击释放星界奇点").apply {
                isAccessibilityElement = true
            }
        )
        content.setAccessibilityActions(entity = body, semanticId = SEMANTIC_PRISM) {
            onClick(label = "释放星界奇点") {
                onPurify()
                true
            }
        }
    }

    private fun attachCrystalCollider(body: Entity) {
        body.components.set(CollisionComponent(listOf(ShapeResource.createSphere(0.45f)), PhysicsMaterialResource(0.2f, 0.6f, 0.2f)))
        body.components.set(InteractableComponent())
    }

    fun updateValue(body: Entity, text: String) {
        body.components.get<AccessibilityComponent>()?.value = text
    }
}
