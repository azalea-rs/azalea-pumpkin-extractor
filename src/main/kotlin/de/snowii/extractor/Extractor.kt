package de.snowii.extractor

import com.google.gson.GsonBuilder
import com.google.gson.JsonElement
import de.snowii.extractor.extractors.*
import de.snowii.extractor.extractors.non_registry.*
import net.fabricmc.api.ModInitializer
import net.minecraft.server.MinecraftServer
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.io.FileWriter
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.Optional
import kotlin.system.measureTimeMillis

object Extractor {
    private val logger: Logger = LoggerFactory.getLogger("extractor")

    @JvmStatic
    fun onServerStarted(server: MinecraftServer) {
        logger.info("Starting azalea-pumpkin-extractor")


        val extractors = arrayOf(
            StreamCodecs(),
            Potion(),
            Sounds(),
            WorldEvent(),
            Enchantments(),
            ScoreboardDisplaySlot(),
            Particles(),
            EntityAttributes(),
            EntityStatuses(),
            MessageType(),
            SoundCategory(),
            EntityPose(),
            GameEvent(),
            GameRules(),
            Packets(),
            Screens(),
            Tags(),
            Entities(),
            Items(),
            DataComponent(),
            Blocks(),
            Translations(),
            DamageTypes(),
            Fluids(),
            Properties(),
            FlowerPotTransformation(),
        )

        val outputDirectory: Path
        try {
            outputDirectory = Files.createDirectories(Paths.get("pumpkin_extractor_output"))
        } catch (e: IOException) {
            logger.info("Failed to create output directory.", e)
            return
        }

        val gson = GsonBuilder().disableHtmlEscaping().setPrettyPrinting().create()


        val timeInMillis = measureTimeMillis {
            for (ext in extractors) {
                try {
                    val out = outputDirectory.resolve(ext.fileName())
                    val fileWriter = FileWriter(out.toFile(), StandardCharsets.UTF_8)
                    gson.toJson(ext.extract(server), fileWriter)
                    fileWriter.close()
                    logger.info("Wrote " + out.toAbsolutePath())
                } catch (e: java.lang.Exception) {
                    logger.error(("Extractor for \"" + ext.fileName()) + "\" failed.", e)
                }
            }
        }
        logger.info("Done, took ${timeInMillis}ms")
        server.halt(false)

    }

    interface Extractor {
        fun fileName(): String

        @Throws(Exception::class)
        fun extract(server: MinecraftServer): JsonElement
    }
}
