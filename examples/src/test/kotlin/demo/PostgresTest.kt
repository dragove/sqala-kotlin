package demo

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres
import kotlin.test.Test

class PostgresTest {
    @Test
    fun queries() {
        EmbeddedPostgres.start().use { postgres ->
            postgres.postgresDatabase.connection.use(::verifyQueries)
        }
    }
}
