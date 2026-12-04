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

import jakarta.persistence.EntityManagerFactory
import org.mbari.oni.jpa.ChangeEvent.DataType

import java.lang.reflect.{InvocationHandler, Method, Proxy}

class ConceptChangeResolverFailureSuite extends munit.FunSuite:

    test("a failed entity manager lookup resolves to None") {
        val entityManagerFactory = Proxy
            .newProxyInstance(
                classOf[EntityManagerFactory].getClassLoader,
                Array[Class[?]](classOf[EntityManagerFactory]),
                new InvocationHandler:
                    override def invoke(proxy: Object, method: Method, args: Array[Object]): Object =
                        throw new IllegalStateException("database unavailable")
            )
            .asInstanceOf[EntityManagerFactory]

        val resolver = ConceptChangeResolver(entityManagerFactory)
        assertEquals(resolver.resolve(DataType.CONCEPT, java.lang.Long.valueOf(1)), None)
    }
