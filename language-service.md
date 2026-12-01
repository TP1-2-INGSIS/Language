# Language Service · Especificación

Servicio que concentra todo lo que depende del lenguaje de programación de un snippet: validar, formatear, lintear, ejecutar y testear. Hoy soporta **PrintScript** (1.0 y 1.1), pero el diseño permite sumar otros lenguajes sin tocar el resto del sistema. Stack: Kotlin, Spring Boot 4, JVM 21, Gradle Kotlin DSL. Escucha en el puerto **8080** (`EXPOSE 8080` en el Dockerfile). La visión general, los comandos y las herramientas de calidad están en `README.md`; este documento es la referencia de contrato y comportamiento.

## 1. Contexto y responsabilidad

```
UI ──▶ Snippets ──HTTP / WS──▶ Language
          │  ▲                    ▲
          │  └─ resultados ◀── Redis Streams (tasks:printscript → tasks:results)
          └──▶ Permissions
```

Snippets es el **único cliente**. Language:

- No guarda nada: sin base de datos ni estado entre requests.
- No conoce usuarios, snippets ni permisos, y no valida identidad (solo es alcanzable por la red interna).
- No decide qué reglas usar: las recibe en cada request o tarea.
- No guarda tests: recibe de a uno por request.

## 2. Arquitectura

Capas (`ingsis.language`):

| Paquete | Contenido |
|---|---|
| `resources` | Capa HTTP: `LanguageResource` (endpoints), `GlobalExceptionHandler` (JSON malformado -> 400), `ResponseMapper` (`DomainError` -> HTTP), `dtos`. |
| `websocket` | `ExecutionSocketConfig` y `ExecutionWebSocketHandler` (`/languages/{lang}/run`). |
| `services` | `LanguageService` (fachada), `ExecutionService`, `TestingService`, `LanguageRegistry`. |
| `worker` | `RedisTaskWorker` (consumidor de Redis Streams), `TaskProcessor`, `events/` (`TaskEvent`, `TaskResultEvent`, `TaskType`, `TaskStatus`). |
| `domain/engine` | Contratos Kotlin puros: `LanguageEngine`, `CodeValidator`, `CodeFormatter`, `CodeLinter`, `CodeExecutor`, `InteractiveExecutor`. Implementación en `printscript/` (`PrintScriptEngine`, `PrintScriptRunner`, `CncPrintScriptRunner`, `RuleConfigMapper`). |
| `domain/model` | `Language`, `Diagnostic` y `ValidationReport` (ambos en `ValidationReport.kt`), `ExecutionReport`, `TestReport`, `ExecutionIO`, `DomainError`, `LanguageResult`, `InvalidRulesException`. |
| `config` | `EngineConfig` (beans de los motores, lee `engine.properties`), `WebModeEnvironmentPostProcessor` (en `APP_MODE=web` saca Redis del health y del readiness), `@ConditionalOnWebApi` (controllers y WebSocket solo en `web`/`all`). |
| `execution` | `EngineGuard` (timeout de toda llamada al motor sobre un pool acotado), `StuckExecutionMonitor` (hilos que ignoran la interrupción), `LivenessReporter` (dueño del `LivenessState`). |
| `security` | Autenticación interna: `InternalTokenVerifier`, `InternalTokenFilter` (HTTP) e `InternalTokenHandshakeInterceptor` (WebSocket), cableados por `InternalAuthConfig` solo en `web`/`all`. |

Decisiones clave:

- **Capacidades por interfaz.** Un motor implementa `LanguageEngine` (`name`, `versions`, `engineVersion`) más las capacidades que soporta (`CodeValidator`, `CodeFormatter`, `CodeLinter`, `CodeExecutor`, `InteractiveExecutor`). `LanguageRegistry` recibe todos los `LanguageEngine` (beans de Spring), busca por nombre sin distinguir mayúsculas, verifica la versión y hace el cast a la capacidad pedida; si falta devuelve `CAPABILITY_NOT_SUPPORTED`.
- **Errores como valores.** Los servicios devuelven `LanguageResult<T>` (`Success` / `Failure(DomainError)`). `DomainError` es sellado: `LanguageNotFound`, `UnsupportedVersion`, `CapabilityNotSupported`, `InvalidSource`, `InvalidRules`, `ExecutionTimeout`.
- **El test es orquestación.** `TestingService` ejecuta por `ExecutionService` y pasa si no hubo error y `outputs == expectedOutputs` (mismos elementos, mismo orden).
- **Mismo código para REST y worker.** `TaskProcessor` usa los mismos servicios que los controllers.

## 3. API HTTP

JSON UTF-8; los POST exigen `Content-Type: application/json`. Todo request (incluido el handshake del WebSocket) debe traer `X-Internal-Token` con el valor de `INTERNAL_API_TOKEN`; si falta o no coincide: `401 UNAUTHORIZED` con el formato de error de abajo. Exentos: `/actuator/health` y `/actuator/health/**`. `{lang}` es el id del lenguaje (`printscript`), `version` la versión (`"1.0"` o `"1.1"`). Un body ilegible o sin `version` da `400 BAD_REQUEST`.

Formato de error:

```json
{ "error": "CODE", "message": "texto", "details": [], "diagnostics": [ { "rule": "...", "message": "...", "line": 1, "column": 1 } ] }
```

| HTTP | `error` | Cuándo |
|---|---|---|
| 400 | `BAD_REQUEST` | Body mal formado o falta `version`. |
| 400 | `UNSUPPORTED_VERSION` | La versión no está en `versions` del motor. |
| 400 | `INVALID_RULES` | `rules` no es JSON válido o no es un objeto. |
| 404 | `LANGUAGE_NOT_FOUND` | `{lang}` no registrado. |
| 401 | `UNAUTHORIZED` | Falta `X-Internal-Token` o no coincide. |
| 422 | `INVALID_SOURCE` | `format` sobre código que no valida; `diagnostics` trae los errores. También cualquier operación cuyo código excede la profundidad que soporta el motor (expresión o anidamiento demasiado largo: CNC recursa sobre el AST y desborda la pila). |
| 422 | `EXECUTION_TIMEOUT` | validate / format / lint / execute / test superaron `ingsis.execution.timeout` (10 s). Mensaje `Tiempo de ejecución agotado (10 s)`. |
| 500 | `ENGINE_ERROR` | El motor falló con un `Error` de la JVM (p. ej. memoria agotada). |
| 503 | `BUSY` | Todos los hilos del motor ocupados y la cola llena. Transitorio. |
| 501 | `CAPABILITY_NOT_SUPPORTED` | El motor no implementa la operación. |

Un diagnóstico es `{rule, message, line, column}`, con línea y columna desde 1.

### `GET /languages`

```json
[ { "id": "printscript", "versions": ["1.0", "1.1"], "engineVersion": "1.6.1" } ]
```

### `POST /languages/{lang}/validate`

Request `{ "content": "...", "version": "1.1" }`. Responde siempre 200:

```json
{ "valid": false, "errors": [ { "rule": "parser", "message": "...", "line": 1, "column": 17 } ] }
```

`valid: true` con `errors: []` si el código es correcto. `rule` es `lexer`, `parser`, `semantic` o `runtime` (según el tipo de error de CNC).

### `POST /languages/{lang}/format`

Request `{ "content": "...", "version": "1.1", "rules": { ... } }`. `rules` es opcional (sin él, o `null`, se usa `{}`). Primero valida: si el código no es válido responde `422 INVALID_SOURCE` con los diagnósticos y nunca devuelve el código sin cambios. 200: `{ "formatted": "..." }`. Las keys aceptadas están en la sección 5.

### `POST /languages/{lang}/lint`

Request igual a `format`. 200: `{ "violations": [ {rule, message, line, column} ] }` (lista vacía = cumple las reglas). Con código que no parsea no hay 422: responde 200 con un diagnóstico de `rule` `syntax`. Para el resto, `rule` es la key de la regla violada (`identifierFormat`, `mandatory-variable-or-literal-in-println`, `mandatory-variable-or-literal-in-readInput`).

### `POST /languages/{lang}/execute`

Request `{ "content": "...", "version": "1.1", "inputs": ["Ana"] }`. Siempre 200; el error de ejecución viaja en el body:

```json
{ "outputs": ["Ana"], "error": null }
{ "outputs": [], "error": { "rule": "runtime", "message": "...", "line": 1, "column": 1 } }
```

- Los `inputs` se consumen en orden por cada `readInput`; si faltan, la ejecución termina con un error `runtime`. El prompt de `readInput` no se incluye en `outputs`.
- `readEnv` lee de un mapa vacío (en REST no hay forma de pasar `env`), nunca del entorno del servidor.
- Un error de lexer, parser o semántico se informa como `error` con esa `rule`.
- CNC solo informa posición en algunos errores; si no la trae, el diagnóstico es `1:1`.
- **Timeout:** como toda llamada al motor, corre en un pool acotado con un límite de reloj de `ingsis.execution.timeout` (10 s, cola incluida). Al vencer responde `422 EXECUTION_TIMEOUT` y el hilo se interrumpe (ver sección 9, liveness).

### `POST /languages/{lang}/test`

Request `{ "content", "version", "inputs", "expectedOutputs" }`. Siempre 200:

```json
{ "passed": false, "expectedOutputs": ["Hola Ana"], "actualOutputs": ["Hola  Ana"], "error": null }
```

`passed` es `true` solo si no hubo error y los outputs coinciden exactamente y en orden. Si hubo error, `passed: false` con `error` y los outputs que llegaron a imprimirse.

## 4. WebSocket `/languages/{lang}/run`

Ejecución interactiva con `println` y `readInput` en vivo. Solo está registrado con `APP_MODE=web` o `all`. Lo consume Snippets (relay para la UI) por la red interna: `ws://language-service:8080/languages/{lang}/run`. Mensajes JSON de texto (máximo 1 MB).

| Dirección | Mensaje | Cuándo |
|---|---|---|
| cliente -> servidor | `{"type":"start","content":"...","version":"1.1","env":{"K":"V"}}` | Primer mensaje; `env` opcional (alimenta `readEnv`). |
| cliente -> servidor | `{"type":"input","value":"..."}` | Respuesta a un `input-request` (se ignora si no se espera input). |
| cliente -> servidor | `{"type":"stop"}` | Cancela y cierra la sesión (cierre normal). |
| servidor -> cliente | `{"type":"output","value":"..."}` | En cada `println`. |
| servidor -> cliente | `{"type":"input-request","prompt":"..."}` | En cada `readInput`; el programa queda bloqueado. |
| servidor -> cliente | `{"type":"finished"}` | Fin normal; luego cierra con 1000. |
| servidor -> cliente | `{"type":"error","message":"...","line":1,"column":1}` | Lenguaje o versión desconocidos, error de sintaxis o de runtime, timeout, `busy`; `line` y `column` solo si se conocen. Luego cierra. |

Reglas y límites (ver tabla de variables en la sección 6):

- Antes de ejecutar valida el código: un error de sintaxis o semántico produce `error` sin ningún `output`.
- Si no llega `start` en **10 s** (`ingsis.execution.start-timeout-seconds`, sin variable de entorno) se cierra con 1008. Un mensaje no JSON, de `type` desconocido o un segundo `start` también cierran con 1008.
- Espera de `input`: **60 s** (`EXECUTION_INPUT_TIMEOUT`). Duración total: **300 s** (`EXECUTION_MAX_DURATION`). Tiempo de motor: **10 s** (`INGSIS_EXECUTION_TIMEOUT`), que cuenta validación y ejecución pero no el tiempo bloqueado esperando un `input`; al vencer manda `error` `Tiempo de ejecución agotado (10 s)` y cierra con 1011. Al vencer cualquiera se envía `error` y se cierra.
- Concurrencia: pool acotado de **8** sesiones (`EXECUTION_MAX_SESSIONS`); si está lleno, `error` con mensaje `busy` y cierre 1011.
- `stop` o la desconexión interrumpen el hilo. Si el hilo ignora la interrupción, la sesión igual se cierra y el hilo pasa a `StuckExecutionMonitor` (sección 9).

## 5. Mapeo de reglas (`RuleConfigMapper`)

Snippets envía `rules` como objeto JSON; `RuleConfigMapper` lo traduce a las keys de CNC. **Las keys desconocidas se ignoran**; si `rules` no es JSON o no es un objeto, `400 INVALID_RULES`. Un valor `null` equivale a no enviar la key.

| Operación | Key | Tipo |
|---|---|---|
| lint | `identifierFormat` (alias `identifier_format`) | string: `"camel case"` o `"snake case"` |
| lint | `mandatory-variable-or-literal-in-println` | boolean |
| lint | `mandatory-variable-or-literal-in-readInput` | boolean |
| format | `enforce-spacing-before-colon-in-declaration` | boolean |
| format | `enforce-spacing-after-colon-in-declaration` | boolean |
| format | `enforce-spacing-around-equals` | boolean |
| format | `enforce-no-spacing-around-equals` | boolean |
| format | `mandatory-single-space-separation` | boolean |
| format | `mandatory-space-surrounding-operations` | boolean |
| format | `line-breaks-after-println` | integer |
| format | `mandatory-line-break-after-statement` | boolean |
| format | `if-brace-below-line` | boolean |
| format | `if-brace-same-line` | boolean |
| format | `indent-inside-braces` (alias `indent-inside-if`) | integer |

CNC aplica una sola regla "de estructura" por llamada, así que el formateo corre en pasadas sucesivas, en este orden: (1) espaciado + `line-breaks-after-println`, (2) `mandatory-line-break-after-statement`, (3) llave del `if`, (4) indentación. Las pasadas vacías se omiten, por lo que las reglas se pueden combinar.

## 6. Worker asíncrono (Redis Streams)

Con `APP_MODE=worker` o `all`, `RedisTaskWorker` (`SmartLifecycle`) consume el stream de tareas y publica resultados; con `web` no arranca. Ambos mensajes llevan el JSON en el campo `data`.

**`TaskEvent`**: `taskId`, `snippetId`, `type` (`VALIDATE` | `LINT` | `FORMAT` | `TEST` | `EXECUTE`), `language`, `version`, `content`, `rules` (JSON como string, default `"{}"`), `inputs`, `expectedOutputs`, `contentHash` (SHA-256 hex, opcional), `requestId` (opcional, id de correlación de la request original; solo se usa para logs; si falta o es inválido se ignora, igual que los campos desconocidos).

**`TaskResultEvent`**: `taskId`, `snippetId`, `type`, `contentHash` (eco, para que el consumidor descarte resultados viejos), `attempts`, `status`, `success` (`status == OK`, por compatibilidad), `errors` (`{rule, message, line, column}`), `formattedContent`, `outputs`, `passed`, `errorMessage`.

**`status`**

- `OK`: se procesó. LINT trae las violaciones en `errors` (vacío = cumple). FORMAT trae `formattedContent`. VALIDATE trae `errors` vacío. TEST y EXECUTE traen `outputs` (y `passed` en TEST).
- `INVALID_SOURCE`: el código no parsea (VALIDATE inválido, LINT con diagnóstico `syntax`, FORMAT sobre código inválido, o EXECUTE/TEST con error `lexer`, `parser` o `semantic`).
- `FAILED`: error no reintentable (lenguaje o versión no soportados, reglas inválidas, capacidad ausente, timeout de ejecución `Tiempo de ejecución agotado (10 s)`), que se publica de inmediato, o intentos agotados. `errorMessage` dice el motivo.

Un error de runtime del programa es `OK` con `errors`. CNC puede detectar errores semánticos en tiempo de ejecución y los reporta en `1:1`, así que pueden salir como `runtime`.

**Observabilidad.** `TaskProcessor.process` está anotado con `@Trace(dispatcher = true)` (`com.newrelic.agent.java:newrelic-api`), de modo que cada tarea es una transacción de background en New Relic APM, nombrada `Worker/<TaskType>` (ej. `Worker/LINT`) y con los atributos custom `taskId`, `type` y `snippetId`. El agente lo provee la imagen base vía `JAVA_TOOL_OPTIONS`; sin agente, la API es un no-op.

**Tolerancia a fallos**

- Al arrancar y en cada vuelta procesa primero sus pendientes (`XREADGROUP` con id `0`) y después los nuevos (`>`).
- Periódicamente (la mitad de `REDIS_CLAIM_IDLE_MS`, acotado) reclama entradas colgadas de consumers caídos (XPENDING + XCLAIM con `minIdle = REDIS_CLAIM_IDLE_MS`) y las procesa.
- El `XACK` va después de publicar el resultado. Si hay una excepción, la entrada queda pendiente y se reintenta.
- Al llegar a `REDIS_MAX_ATTEMPTS` entregas copia la entrada al stream de dead letters, publica `FAILED` con la causa y hace ACK (se saltea el mensaje venenoso).
- **Dead letters** (`tasks:printscript:dead`, `REDIS_STREAM_DEAD`, `MAXLEN ~ 10000`): los campos originales de la entrada (`data`) más `originalId`, `reason`, `attempts` y `failedAt` (ISO-8601). Van ahí los intentos agotados y los mensajes venenosos (sin JSON, `type` desconocido, sin `taskId`). Un timeout de ejecución NO es dead letter: es un resultado normal del código del usuario (`FAILED`, sin reintento, ACK). Inspección y replay: README.
- Un timeout no bloquea el loop: el consumidor espera como mucho el timeout y sigue; el hilo del motor queda a cargo de `StuckExecutionMonitor`.
- Si el hilo del loop muere por un `Error` de la JVM, la liveness pasa a BROKEN (antes moría en silencio y la réplica quedaba sin consumir).
- `tasks:results` se recorta con `MAXLEN ~ 10000`.
- Mensaje con JSON legible pero tarea inválida (`type` desconocido, etc.) y con `taskId`: dead letter, `FAILED` con `errorMessage` y ACK. Sin JSON o sin `taskId`: dead letter y ACK, sin resultado (no hay a quién correlacionarlo).
- `REDIS_CLAIM_IDLE_MS` debe superar la duración de la tarea más larga; si no, una tarea viva puede procesarse dos veces (inocuo con consumidores idempotentes).
- Si el grupo o el stream se pierden (NOGROUP) o Redis estaba caído al arrancar, el loop recrea el grupo.

**Variables de entorno**

| Variable | Default | Descripción |
|---|---|---|
| `APP_MODE` | `all` | `web` (solo HTTP/WS), `worker` (solo Redis), `all` (ambos). |
| `REDIS_URL` | `redis://localhost:6379` | Conexión a Redis. |
| `REDIS_STREAM_TASKS` | `tasks:printscript` | Stream de entrada. |
| `REDIS_STREAM_RESULTS` | `tasks:results` | Stream de salida. |
| `REDIS_STREAM_GROUP` | `language-workers` | Consumer group (se crea con MKSTREAM si falta). |
| `REDIS_STREAM_CONSUMER` | hostname | Nombre del consumer; único por réplica. |
| `REDIS_MAX_ATTEMPTS` | `3` | Entregas antes de publicar `FAILED`. |
| `REDIS_CLAIM_IDLE_MS` | `60000` | Inactividad para reclamar entradas de consumers caídos. |
| `REDIS_STREAM_DEAD` | `tasks:printscript:dead` | Stream de dead letters (`MAXLEN ~ 10000`). |
| `INGSIS_EXECUTION_TIMEOUT` | `10s` | Límite de reloj de cada llamada al motor (HTTP, worker y tiempo de motor del WebSocket). |
| `INGSIS_EXECUTION_POOL_SIZE` | `8` | Hilos del motor para HTTP y worker. |
| `INGSIS_EXECUTION_QUEUE_CAPACITY` | `64` | Llamadas en espera; con la cola llena, `503 BUSY` (el worker reintenta). |
| `INGSIS_EXECUTION_STUCK_THRESHOLD` | `2` | Hilos trabados a partir de los cuales la liveness pasa a DOWN. |
| `INGSIS_EXECUTION_STUCK_GRACE` | `5s` | Tiempo tras la interrupción para considerar trabado un hilo (y período de re-chequeo). |
| `INTERNAL_API_TOKEN` | (vacío) | Token compartido para `X-Internal-Token` (`web`/`all`). Vacío con la auth habilitada: no arranca. |
| `INTERNAL_AUTH_ENABLED` | `true` | Solo `true` o `false`; cualquier otro valor no arranca. `false` (tests, compose local) loguea un WARN. |
| `EXECUTION_INPUT_TIMEOUT` | `60` | Segundos esperando un `input` en el WebSocket. |
| `EXECUTION_MAX_DURATION` | `300` | Segundos máximos de una sesión WebSocket. |
| `EXECUTION_MAX_SESSIONS` | `8` | Sesiones WebSocket simultáneas. |

## 7. `engineVersion` y revalidación

`GET /languages` publica `engineVersion` por lenguaje: es la versión del artefacto CNC (`cncVersion` en `gradle.properties`, hoy `1.6.1`). El build la inyecta en `engine.properties` (`printscript.engine-version=${cncVersion}`) y `EngineConfig` la pasa a `PrintScriptEngine` (`unknown` si no se pudo leer).

Snippets (`EngineVersionWatcher`) consulta `GET /languages` al arrancar y cada 10 minutos (`engine.check-interval`). Compara cada `engineVersion` con la última guardada en su tabla `language_engine_version`; si difiere o el lenguaje es nuevo, encola una tarea LINT por snippet por el pipeline asíncrono y guarda la versión. Así, cada versión nueva del parser re-evalúa todos los snippets. Para disparar una revalidación basta subir `cncVersion` y desplegar.

## 8. Agregar un lenguaje

1. Crear una clase Kotlin pura en `domain/engine/<lenguaje>/` que implemente `LanguageEngine` (`name` en minúsculas, `versions`, `engineVersion`) y las capacidades que soporte (`CodeValidator`, `CodeFormatter`, `CodeLinter`, `CodeExecutor`, y `InteractiveExecutor` si quiere WebSocket). Las capacidades que omita responden 501 `CAPABILITY_NOT_SUPPORTED`.
2. Devolver `LanguageResult.Failure(DomainError.InvalidSource(...))` para código inválido en `format`, y `DomainError.InvalidRules` para reglas inválidas (como hace `PrintScriptEngine` capturando `InvalidRulesException`).
3. Registrarla como bean en `config/EngineConfig.kt`. `LanguageRegistry` recibe todos los `LanguageEngine`, así que controllers, WebSocket y worker no cambian.
4. Si usa un artefacto externo, exponer su versión en `engineVersion` para que Snippets revalide al actualizarlo.
5. Agregar tests unitarios (sin contexto Spring) y mantener el gate de cobertura de 80 %.
6. El campo `language` de los `TaskEvent` ya se resuelve por el registro, sin cambios en el worker.

## 9. Requisitos no funcionales

- Tests unitarios del motor, del registry, de los controllers, del WebSocket y del worker (Testcontainers con `redis:7-alpine`, requiere Docker). Cobertura mínima 80 % (JaCoCo).
- **Health** (Actuator, puerto 8080, sin token): solo se expone `health`, sin detalles. `/actuator/health/liveness` = `livenessState`; `/actuator/health/readiness` = `readinessState` + Redis en `worker`/`all` (en `web` solo `readinessState`, porque el modo web no usa Redis). En `APP_MODE=worker` el servidor embebido sigue levantado pero solo sirve los endpoints de health (los controllers y el WebSocket no existen), para que Swarm pueda chequearlo.
- **Liveness y hilos trabados.** La JVM no puede matar un hilo. Si una llamada al motor vence y su hilo ignora la interrupción, sigue ocupando un hilo del pool y un core. `StuckExecutionMonitor` lo cuenta como trabado si sigue corriendo `INGSIS_EXECUTION_STUCK_GRACE` después; con `INGSIS_EXECUTION_STUCK_THRESHOLD` (2) trabados publica `LivenessState.BROKEN` y `/actuator/health/liveness` responde 503, así el healthcheck de Swarm reinicia el contenedor. Si los hilos terminan, vuelve a `CORRECT`.
- **Logs de negocio.** INFO con formato `<evento> clave=valor ...`; el agente de New Relic reenvía los logs de Logback con el MDC como atributos. Nunca se loguea código, tokens, reglas ni inputs/outputs. Claves MDC (siempre limpiadas en `finally`): `requestId`, `userId`, `snippetId`, `taskId`, `taskType`. No hay INFO por request HTTP (Snippets loguea el evento de negocio).

  | Evento | Nivel | Campos | Dónde |
  |---|---|---|---|
  | `task.processed` | INFO | taskId, snippetId, type, status, durationMs, attempt | worker, por tarea terminada |
  | `task.retry` | WARN | taskId, snippetId, type, attempt, maxAttempts, error | worker, intento fallido que se reintenta |
  | `task.dead_lettered` | WARN | taskId, snippetId, type, reason, attempts, entryId, stream | worker, al enviar al dead letter |
  | `run.session.started` | INFO | language, version | WebSocket, al aceptar `start` |
  | `run.session.finished` | INFO | language, version, outcome (`finished`/`error`/`stopped`/`timeout`/`busy`), durationMs, inputsRequested | WebSocket, al cerrar la sesión |

  `requestId` sale del header `X-Request-ID` (8-64 caracteres `[A-Za-z0-9._-]`; si no es válido se ignora) en HTTP y en el handshake del WebSocket (se guarda en los atributos de la sesión), y del campo `requestId` del `TaskEvent` en el worker. Mientras se procesa una tarea el MDC lleva `taskId`, `snippetId`, `taskType` y `requestId`.
- `./gradlew check` corre ktlint, detekt, tests y la verificación de cobertura; es lo mismo que ejecuta CI.
- Dependencia del motor: `com.github.TP1-2-INGSIS:printscript` desde GitHub Packages (ver README, sección 4.1).
