package cu.nodo.dm

import org.junit.Assert.assertEquals
import org.junit.Test

class UtilTest {
    @Test fun lee_el_sh() = assertEquals("O'Brien.mp4", Util.parseSh("ren 'abc.webp' 'O'\\''Brien.mp4'")["abc"])
    @Test fun detecta_serie() = assertEquals("Dr. Stone", Util.serie("Dr. Stone T02E05 [720p].mkv"))
    @Test fun ordena_capitulos() = assertEquals(listOf("Ep 2", "Ep 10"), listOf("Ep 10", "Ep 2").sortedBy { Util.natural(it) })
    @Test fun numero_de_capitulo() = assertEquals(5, Util.episode("Serie - 05.mp4"))
    @Test fun ordena_el_lote_del_bot() = assertEquals(
        listOf("03 Benriya - E03.mp4", "10 Benriya [AFLV].mp4"),
        Util.chapterOrder(listOf("10 Benriya [AFLV].mp4", "03 Benriya - E03.mp4")) { it }
    )
}
