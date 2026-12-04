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

package org.mbari.oni.etc.sse

import java.time.Duration

/**
 * Configuration for the server-sent events endpoint from application.conf/reference.conf
 * @param enable
 *   true if the SSE endpoint should be registered
 * @param path
 *   the path, relative to the server's context path, that clients connect to, e.g. "events"
 * @param heartbeat
 *   how often a comment frame is sent to keep connections alive through proxies that drop idle connections
 */
final case class SseConfig(enable: Boolean, path: String, heartbeat: Duration)
