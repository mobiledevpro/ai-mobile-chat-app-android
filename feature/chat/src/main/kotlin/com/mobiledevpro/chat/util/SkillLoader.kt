package com.mobiledevpro.chat.util

import android.content.Context
import com.mobiledevpro.chat.domain.model.AgentSkill
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader

/**
 * A utility class for loading skill definitions from the assets folder.
 * Created on Jun 12, 2026.
 *
 */
class SkillLoader(val context: Context) {

    fun loadSkillsFromAssets(): List<AgentSkill> {
        val assetManager = context.assets
        val skillsList = mutableListOf<AgentSkill>()

        try {
            val folders = assetManager.list(SKILLS_DIR) ?: return emptyList()
            for (folder in folders) {
                val filePath = "$SKILLS_DIR/$folder/SKILL.md"
                val inputStream = assetManager.open(filePath)
                val content = BufferedReader(InputStreamReader(inputStream)).use { it.readText() }

                parseSkill(content)?.let { skillsList.add(it) }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
        return skillsList
    }


    private fun parseSkill(rawContent: String): AgentSkill? {
        val parts = rawContent.split("---")
        if (parts.size < 3) return null // Missing frontmatter boundaries

        val frontmatter = parts[1]
        val body = parts.subList(2, parts.size).joinToString("---").trim()

        var name = ""
        var description = ""
        var paramsJson: JSONObject? = null

        frontmatter.lines().forEach { line ->
            when {
                line.startsWith("name:") -> name = line.substringAfter("name:").trim()
                line.startsWith("description:") -> description =
                    line.substringAfter("description:").trim()

                line.trim().startsWith("parameters:") -> {
                    val rawJson = frontmatter.substringAfter("parameters:").trim()
                    paramsJson = JSONObject(rawJson)
                }
            }
        }

        if (name.isEmpty() || description.isEmpty()) return null

        // OpenAPI function description, LiteRT-LM puts it into the model's chat template
        val toolDescription = JSONObject()
            .put("name", name)
            .put("description", description)

        paramsJson?.let {
            toolDescription.put("parameters", normalizeSchemaTypes(it))
        }

        return AgentSkill(
            name = name,
            description = description,
            fullInstructions = body,
            rawContent = rawContent,
            toolDescriptionJson = toolDescription.toString()
        )
    }

    /**
     * SKILL.md files use uppercase types (OBJECT, STRING), JSON schema expects lowercase ones
     */
    private fun normalizeSchemaTypes(json: JSONObject): JSONObject {
        json.optString("type").takeIf { it.isNotEmpty() }?.let { type ->
            json.put("type", type.lowercase())
        }

        json.optJSONObject("properties")?.let { properties ->
            properties.keys().forEach { key ->
                // Recursive tree walk evaluation for nested object types
                normalizeSchemaTypes(properties.getJSONObject(key))
            }
        }

        json.optJSONObject("items")?.let(::normalizeSchemaTypes)

        return json
    }


    companion object {
        private const val SKILLS_DIR = "skills"
    }

}