# Language Service

Microservicio computacional para el análisis, ejecución, formateo y testing de snippets de código para múltiples lenguajes (ej: PrintScript, Python, etc.).

Construido sobre **Spring Boot 4**, **Kotlin** y **Gradle Kotlin DSL**.

---

## 1. Arquitectura y Filosofía de Diseño

El servicio sigue una arquitectura limpia de capas con doble vía de activación (síncrona para UI interactiva y asíncrona para procesamiento batch con Redis Streams):

```mermaid
flowchart TD
    subgraph Sincrono["1. Vía Síncrona (Tiempo Real: 5 a 15 ms)"]
        Client["Cliente / Snippets Service"] -->|HTTP / JSON| Resource["LanguageResource (Spring WebMVC)"]
        Resource --> Service["LanguageService (Fachada)"]
    end

    subgraph Asincrono["2. Vía Asíncrona (Procesamiento Batch)"]
        RedisStream["Redis Stream (tasks:printscript)"] -->|XREADGROUP| Worker["RedisTaskWorker"]
        Worker --> TaskProc["TaskProcessor"]
    end

    Service --> ExecService["ExecutionService"]
    Service --> TestService["TestingService"]
    TaskProc --> Service
    TaskProc --> ExecService
    TaskProc --> TestService

    ExecService --> Registry["LanguageRegistry"]
    Service --> Registry
    Registry --> PSEngine["PrintScriptEngine (Pure Kotlin)"]
    Registry --> OtherLangs["Otros Motores (Python, etc.)"]
```

### Principios Clave:
* **The Twelve-Factor App (Factores V y VI):** El mismo binario soporta ejecución como API Web (`APP_MODE=web`), Worker de colas (`APP_MODE=worker`) o Híbrido (`APP_MODE=all`), garantizando inmutabilidad y despliegue elástico en Docker Swarm.
* **Inversión de Dependencias (DIP) y Aislamiento:** Los motores de lenguaje son **Kotlin puro**, sin anotaciones ni dependencias de Spring. El ensamblado de beans vive en `config/EngineConfig.kt`, permitiendo correr pruebas unitarias en milisegundos sin levantar el contexto del framework.
* **Segregación de Interfaces (ISP):** Cada lenguaje implementa solo las capacidades que soporta (`validate`, `format`, `lint`, `execute`).
* **Testing como Orquestación (SRP):** El motor no contiene lógica de testing. `TestingService` corre la ejecución a través de `ExecutionService` y evalúa si la salida coincide con el resultado esperado (`expectedOutputs`).
* **Seguridad en Ejecución:** la ejecución interactiva por WebSocket tiene timeouts y un pool acotado de sesiones. `POST /execute` y las tareas del worker **no** tienen timeout propio (ver `language-service.md`).

---

## 2. Estructura de Paquetes (`ingsis.language`)

```text
src/main/kotlin/ingsis/language/
│
├── LanguageApplication.kt     # Entrypoint Spring Boot
│
├── config/                    # Configuración e inyección de dependencias
│   └── EngineConfig.kt        # Registro de motores de dominio puro como beans
│
├── resources/                 # Capa HTTP (Spring WebMVC)
│   ├── LanguageResource.kt    # GET /languages, POST validate, format, lint, execute, test
│   ├── GlobalExceptionHandler.kt # Manejo uniforme de errores JSON malformados
│   ├── ResponseMapper.kt      # Extensiones de mapeo de resultados a ResponseEntity
│   └── dtos/                  # Request / Response DTOs inmutables (Jackson 3)
│
├── services/                  # Casos de uso y orquestación
│   ├── LanguageService.kt     # Fachada orquestadora
│   ├── ExecutionService.kt    # Orquesta ejecución delegando al motor
│   ├── TestingService.kt      # Evalúa aserciones sobre ExecutionService
│   └── LanguageRegistry.kt    # Selector dinámico de implementaciones de LanguageEngine
│
├── worker/                    # Procesamiento asíncrono (Redis Streams)
│   ├── RedisTaskWorker.kt     # Consumidor SmartLifecycle tolerante a fallos (XREADGROUP, recuperación de pendientes, reclaim, XACK tras publicar)
│   ├── TaskProcessor.kt       # Ruteo y procesamiento de tareas hacia los servicios
│   └── events/                # DTOs de eventos (TaskEvent, TaskResultEvent, TaskType)
│
└── domain/                    # Capa de Dominio (Kotlin puro)
    ├── engine/
    │   ├── LanguageEngine.kt  # Contratos base (CodeValidator, CodeFormatter, CodeLinter, CodeExecutor)
    │   └── printscript/       # Adaptador PrintScriptEngine y abstracción PrintScriptRunner
    └── model/
        ├── Language.kt        # Lenguaje expuesto (nombre, versiones, engineVersion)
        ├── ExecutionIO.kt     # Canales de entrada/salida/env para ejecución
        ├── InvalidRulesException.kt # Reglas inválidas (-> 400 INVALID_RULES)
        ├── DomainError.kt     # Errores sellados del dominio (LanguageNotFound, etc.)
        ├── ExecutionReport.kt # Salidas capturadas, status y tiempo
        ├── LanguageResult.kt  # Result pattern funcional (Success / Failure)
        ├── TestReport.kt      # Resultado de prueba (passed, expectedOutputs, actualOutputs)
        └── ValidationReport.kt# Diagnostic (regla, línea, columna) y ValidationReport
```

---

## 3. Endpoints Principales (API Síncrona)

| Método | Endpoint | Descripción |
| :--- | :--- | :--- |
| `GET` | `/languages` | Lista los lenguajes y versiones soportadas |
| `POST` | `/languages/{lang}/validate` | Chequeo sintáctico y semántico (diagnósticos/warnings) |
| `POST` | `/languages/{lang}/format` | Formatea código según reglas de estilo |
| `POST` | `/languages/{lang}/lint` | Valida código según reglas de linting |
| `POST` | `/languages/{lang}/execute` | Ejecuta el código con una lista de inputs y devuelve salidas |
| `WS` | `/languages/{lang}/run` | Ejecución interactiva (ver protocolo abajo) |
| `POST` | `/languages/{lang}/test` | Ejecuta un caso de prueba y reporta `passed: Boolean` y outputs |

---

## 4. Modos de Ejecución (The Twelve-Factor App)

Configurable mediante la variable de entorno `APP_MODE`:

* `APP_MODE=web`: Activa únicamente los endpoints HTTP (modo interactivo para la UI). El consumidor de Redis permanece inactivo.
* `APP_MODE=worker`: Activa el consumidor de Redis Streams para procesar lotes masivos en segundo plano.
* `APP_MODE=all` (Default): Activa tanto los endpoints HTTP como el consumidor de Redis Streams.

### Variables del worker

| Variable | Default | Descripción |
|---|---|---|
| `REDIS_URL` | `redis://localhost:6379` | Conexión a Redis |
| `APP_MODE` | `all` | `web`, `worker` o `all` |
| `REDIS_STREAM_TASKS` | `tasks:printscript` | Stream de entrada |
| `REDIS_STREAM_RESULTS` | `tasks:results` | Stream de salida (`MAXLEN ~ 10000`) |
| `REDIS_STREAM_GROUP` | `language-workers` | Consumer group (se crea con MKSTREAM si falta) |
| `REDIS_STREAM_CONSUMER` | hostname | Nombre del consumer; único por réplica |
| `REDIS_MAX_ATTEMPTS` | `3` | Entregas antes de publicar `FAILED` y hacer ACK |
| `REDIS_CLAIM_IDLE_MS` | `60000` | Inactividad a partir de la cual se reclaman entradas de consumers caídos |

Para EXECUTE/TEST: error lexer, parser o semantic => `INVALID_SOURCE`; error de runtime => `OK` con `errors` (CNC puede detectar errores semánticos en runtime y los reporta siempre en `1:1`). `REDIS_CLAIM_IDLE_MS` debe superar la duración de la tarea más larga, o una tarea viva puede reclamarse y procesarse dos veces (inocuo con consumidores idempotentes).

Contrato de mensajes (`TaskEvent` / `TaskResultEvent`, `status` = `OK` | `INVALID_SOURCE` | `FAILED`, `contentHash`, `attempts`) y semántica de reintentos: ver `language-service.md`, sección 6. Uso de `engineVersion` por Snippets y cómo agregar un lenguaje: secciones 7 y 8 del mismo documento.

---

### Ejecución interactiva por WebSocket (`/languages/{lang}/run`)
WebSocket para correr un programa con `println` y `readInput` en vivo. Activo cuando la API web lo está (`APP_MODE=web` o `all`). Mensajes JSON de texto. Lo consume Snippets (relay para la UI), por la red interna: `ws://language-service:8080/languages/{lang}/run`.

| Dirección | Mensaje | Cuándo |
|---|---|---|
| cliente → servidor | `{"type":"start","content":"…","version":"1.1","env":{"K":"V"}}` | Primer mensaje (`env` opcional) |
| cliente → servidor | `{"type":"input","value":"…"}` | Respuesta a un `input-request` |
| cliente → servidor | `{"type":"stop"}` | Cancela la ejecución |
| servidor → cliente | `{"type":"output","value":"…"}` | En cada `println`, al momento |
| servidor → cliente | `{"type":"input-request","prompt":"…"}` | En cada `readInput`; el programa queda bloqueado |
| servidor → cliente | `{"type":"finished"}` | Fin normal; luego se cierra con 1000 |
| servidor → cliente | `{"type":"error","message":"…","line":1,"column":1}` | Lenguaje/versión desconocidos, error de sintaxis o de runtime, timeout, `"busy"`; `line`/`column` solo si se conocen. Luego se cierra |

* El código se valida antes de ejecutarse: un error de sintaxis o semántico produce `error` sin ningún `output`.
* **Timeouts:** `EXECUTION_INPUT_TIMEOUT` segundos esperando un `input` (default 60), 10 s para recibir `start` y 5 minutos de ejecución total (`EXECUTION_MAX_DURATION`, segundos, default 300). Al vencer se manda `error` y se cierra.
* **Concurrencia:** cada sesión corre en su propio hilo de un pool acotado (`EXECUTION_MAX_SESSIONS`, default 8). Si está lleno: `error` con mensaje `busy` y cierre.
* `stop` o la desconexión del cliente interrumpen el hilo de ejecución. Un programa que hace un loop sin I/O no se puede interrumpir, pero la sesión igual se cierra al vencer el límite total.

## 4.1 Motor PrintScript (CNC)

`CncPrintScriptRunner` usa el motor CNC (`com.github.TP1-2-INGSIS:printscript`, GitHub Packages) para validate / lint / format / execute / test de PrintScript 1.0 y 1.1. La versión del motor sale de `cncVersion` en `gradle.properties` (única fuente de verdad) y se publica como `engineVersion` en cada elemento de `GET /languages`.

* **Credenciales:** el build lee `GITHUB_ACTOR` + `GPR_TOKEN` (o `GITHUB_TOKEN`), o las propiedades `gpr.user` / `gpr.key`. En CI hace falta `permissions: packages: read` y que el paquete de CNC esté compartido con este repo (o un secret `GPR_TOKEN` con `read:packages`). En Docker se pasan como BuildKit secrets `gpr_user` y `gpr_token`.
* **Build local sin token:** desde un checkout de CNC en el tag correspondiente, `./gradlew publishToMavenLocal -PreleaseVersion=<cncVersion>`, y luego `./gradlew -PuseMavenLocal=true check`.
* **Hook de pre-push:** corre `./gradlew check`, que necesita resolver CNC. Sin token, hay que activar `useMavenLocal=true`: se puede dejar fijo en `~/.gradle/gradle.properties` (`useMavenLocal=true`) o exportar `ORG_GRADLE_PROJECT_useMavenLocal=true` al hacer `git push`. Con un token (`GPR_TOKEN` / `gpr.key`) no hace falta.
* **Tests del worker:** usan Testcontainers (`redis:7-alpine`), así que necesitan Docker.
* **Diagnósticos:** `{rule, message, line, column}` con línea y columna desde 1. CNC no informa posición en errores semánticos ni de runtime: en ese caso es `1:1`. `rule` es `lexer`, `parser`, `semantic`, `runtime`, `syntax` (lint sobre código inválido) o la key de la regla de lint violada.
* **Ejecución:** los `inputs` se consumen en orden para `readInput` (si faltan, la ejecución termina con un diagnóstico `runtime`); los `println` se devuelven en `outputs`; el prompt de `readInput` no se incluye en `outputs`. `readEnv` lee de un mapa opcional (vacío por defecto), nunca del entorno del servidor. `PrintScriptRunner.run` recibe un `ExecutionIO` (lambdas) para reutilizarlo en ejecución interactiva.

### Keys de reglas aceptadas

Las keys desconocidas se ignoran; si `rules` no es un objeto JSON, responde 400 `INVALID_RULES`.

| Operación | Key | Tipo |
|---|---|---|
| lint | `identifierFormat` (alias `identifier_format`) | string: `"camel case"` o `"snake case"` |
| lint | `mandatory-variable-or-literal-in-println` | boolean |
| lint | `mandatory-variable-or-literal-in-readInput` | boolean |
| format | `enforce-spacing-before-colon-in-declaration` | boolean (`true` activa la regla; `false` no hace nada) |
| format | `enforce-spacing-after-colon-in-declaration` | boolean |
| format | `enforce-spacing-around-equals` | boolean |
| format | `enforce-no-spacing-around-equals` | boolean |
| format | `mandatory-single-space-separation` | boolean |
| format | `mandatory-space-surrounding-operations` | boolean |
| format | `mandatory-line-break-after-statement` | boolean |
| format | `line-breaks-after-println` | integer |
| format | `indent-inside-braces` (alias `indent-inside-if`) | integer |
| format | `if-brace-below-line` (1.1) | boolean |
| format | `if-brace-same-line` (1.1) | boolean |

CNC aplica una sola regla "de estructura" por llamada; Language las ejecuta en pasadas sucesivas (espaciado + `line-breaks-after-println`, salto por sentencia, llave del if, indentación) para que se puedan combinar.

---

## 5. Desarrollo y Comandos Útiles

```bash
# Ejecutar aplicación en modo desarrollo
./gradlew bootRun

# Ejecutar tests automatizados
./gradlew test

# Generar reporte de cobertura de código (JaCoCo)
./gradlew jacocoTestReport

# Verificar regla de cobertura mínima (0.8 / 80%)
./gradlew jacocoTestCoverageVerification

# Verificar formato y estilo (Ktlint)
./gradlew ktlintCheck

# Auto-formatear código automáticamente (Ktlint)
./gradlew ktlintFormat

# Análisis estático (detekt) y regeneración del baseline
./gradlew detekt
./gradlew detektBaseline

# Chequeo completo (ktlint + detekt + tests + jacoco - lo mismo que corre en CI)
./gradlew check

# Configurar Git hooks (.githooks/)
./gradlew installGitHooks

# Compilar empaquetado ejecutable para producción (Boot JAR)
./gradlew bootJar
```

### 5.1 Herramientas de calidad

Todo corre dentro de `./gradlew check`; los hooks versionados en `.githooks/` (`pre-commit`: ktlintFormat + ktlintCheck, `pre-push`: `check`) se instalan con `./gradlew installGitHooks`.

**ktlint** (1.5.0) se configura en `.editorconfig`. Reglas propias (habilitadas por defecto, acá deshabilitadas):
1. `ktlint_standard_multiline-expression-wrapping = disabled`
2. `ktlint_standard_string-template-indent = disabled`

(`max_line_length = 140` y las trailing commas figuran explícitas pero son iguales al default.)

**detekt** (`dev.detekt` 2.0.0-alpha.6, se usa la línea 2.0 alpha porque 1.23.8, la última estable, es anterior a Kotlin 2.4; no se probó 1.23.x en este repo) se configura en `config/detekt/detekt.yml` (default + cambios comentados). Reglas propias:
1. `MaxLineLength.maxLineLength = 140` (default 120).
2. `TooManyFunctions.allowedFunctionsPerClass = 15` (default 11).
3. `ConstructorParameterNaming.privateParameterPattern` acepta el prefijo `m_` usado por el equipo.

Los hallazgos preexistentes están en `config/detekt/detekt-baseline.xml`; el código nuevo se analiza completo. Ojo: la entrada `TooGenericExceptionCaught:RedisTaskWorker.kt:RedisTaskWorker$e: Exception` cubre tres sitios de catch, por lo que nuevos catch genéricos en esa clase quedan permitidos; limpiar después del PR del worker.

