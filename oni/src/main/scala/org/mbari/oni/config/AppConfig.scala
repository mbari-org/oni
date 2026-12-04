/*
 * Copyright 2024 Monterey Bay Aquarium Research Institute
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.mbari.oni.config

import com.typesafe.config.ConfigFactory
import jakarta.persistence.EntityManagerFactory
import org.mbari.oni.etc.nats.NatsConfig
import org.mbari.oni.etc.sse.SseConfig
import org.mbari.oni.jpa.EntityManagerFactories

/**
 * Parse configuration info from reference.conf and application.conf
 */
object AppConfig:

    private val Config = ConfigFactory.load()

    val Name: String = "oni"

    val Version: String =
        val default = "0.0.0-SNAPSHOT"
        try Option(getClass.getPackage.getImplementationVersion).getOrElse(default)
        catch case _: Exception => default

    val Description: String = "Organism Naming Infrastructure: Knowledge-base and User Accounts"

    val NumberOfThreads: Int = Config.getInt("database.threads")

    /** We should have the same # of max db connections as vertx workers */
    val NumberOfVertxWorkers: Int = NumberOfThreads

    lazy val DefaultJwtConfig: JwtConfig = JwtConfig(
        issuer = Config.getString("basicjwt.issuer"),
        apiKey = Config.getString("basicjwt.client.secret"),
        signingSecret = Config.getString("basicjwt.signing.secret")
    )

    lazy val DefaultHttpConfig: HttpConfig = HttpConfig(
        port = Config.getInt("http.port"),
        stopTimeout = Config.getInt("http.stop.timeout"),
        connectorIdleTimeout = Config.getInt("http.connector.idle.timeout"),
        contextPath = Config.getString("http.context.path")
    )

    lazy val DefaultDatabaseConfig: DatabaseConfig = DatabaseConfig(
        logLevel = Config.getString("database.loglevel"),
        driver = Config.getString("database.driver"),
        url = Config.getString("database.url"),
        user = Config.getString("database.user"),
        password = Config.getString("database.password")
    )

    /** Settings for the in-memory knowledgebase cache. Fails fast at startup if they're invalid. */
    lazy val DefaultCacheConfig: CacheConfig = CacheConfig.from(Config)

    /** NATS is optional. If the settings are missing or invalid we log a warning and run without it. */
    lazy val DefaultNatsConfig: Option[NatsConfig] =
        try
            Some(
                NatsConfig(
                    url = Config.getString("messaging.nats.url"),
                    enable = Config.getBoolean("messaging.nats.enable"),
                    topic = Config.getString("messaging.nats.topic")
                )
            )
        catch
            case e: Exception =>
                System
                    .getLogger(getClass.getName)
                    .log(System.Logger.Level.WARNING, "Failed to load NATS configuration", e)
                None

    /** SSE is optional. If the settings are missing or invalid we log a warning and run without it. */
    lazy val DefaultSseConfig: Option[SseConfig] =
        try
            Some(
                SseConfig(
                    enable = Config.getBoolean("sse.enable"),
                    path = Config.getString("sse.path"),
                    heartbeat = Config.getDuration("sse.heartbeat")
                )
            )
        catch
            case e: Exception =>
                System
                    .getLogger(getClass.getName)
                    .log(System.Logger.Level.WARNING, "Failed to load SSE configuration", e)
                None

    lazy val DefaultEntityManagerFactory: EntityManagerFactory =
        EntityManagerFactories("database")
