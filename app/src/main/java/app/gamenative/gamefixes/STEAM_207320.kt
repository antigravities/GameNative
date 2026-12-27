package app.gamenative.gamefixes

import app.gamenative.data.GameSource
import com.winlator.xenvironment.ImageFs

/**
 * Ys: The Oath in Felghana (Steam)
 *
 * The game renders at 640x480 whatever the container's resolution is, unless its ini says
 * otherwise. 800x600 is the most the Retroid Pocket Classic runs at 60 fps, so only on that device.
 *
 * The renderer section is ignored without Device and Adapter, and having them turns off the
 * game's automatic quality settings, so those are listed too. An existing ini is left alone.
 */
val STEAM_Fix_207320: KeyedGameFix = KeyedDeviceOnlyFix(
    gameSource = GameSource.STEAM,
    gameId = "207320",
    modelSubstring = "Retroid Pocket Classic",
    fix = PrefixFileFix(
        driveCRelativePath = "users/${ImageFs.USER}/Saved Games/FALCOM/ysf_win/ysf_win.ini",
        content = """
            |IniVersion=259
            |
            |[renderer]
            |Device=0
            |Adapter=0
            |BackBufferWidth=800
            |BackBufferHeight=600
            |BackBufferFormat32=1
            |TextureFilter=2
            |Anisotropy=4
            |CompressedTexture=1
            |WaitVSync=1
            |WindVS=1
            |WaterVS=1
            |CloudVS=1
            |PointLightVS=1
            |
        """.trimMargin(),
        keepExisting = true,
    ),
)
