package businesssearch.db

import businesssearch.config.DbConfig
import cats.effect.{IO, Resource}
import com.zaxxer.hikari.HikariConfig
import doobie.hikari.HikariTransactor

object Database:
  def transactor(config: DbConfig): Resource[IO, HikariTransactor[IO]] =
    val hikari = new HikariConfig()
    hikari.setDriverClassName("com.mysql.cj.jdbc.Driver")
    hikari.setJdbcUrl(config.url)
    hikari.setUsername(config.user)
    hikari.setPassword(config.password)
    hikari.setMaximumPoolSize(config.poolSize)
    // Report real affected rows so upserts can tell created / updated / unchanged apart.
    hikari.addDataSourceProperty("useAffectedRows", "true")
    HikariTransactor.fromHikariConfig[IO](hikari)
