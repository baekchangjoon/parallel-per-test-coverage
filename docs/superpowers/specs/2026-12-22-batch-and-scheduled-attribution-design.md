# 설계: 배치 리스너 · 스케줄 실행의 테스트별 귀속 (BSA)

- 날짜: 2026-12-22
- 기준 커밋: `5e1c381` (PR #6 머지, v2.1.0 + PoC 귀속 수정)
- 구현 계획: [`../plans/2026-12-22-batch-and-scheduled-attribution.md`](../plans/2026-12-22-batch-and-scheduled-attribution.md)
- REQ 네임스페이스: `BSA-REQ-0XX`
- 상태: **리뷰 전 초안**

## 1. 배경: 실측으로 확인한 빈틈

실제 shaded 에이전트를 자식 JVM에 붙여(`unattributedExec=true,testKeyHeader=X-Test-Id`) 실행한 결과다.
각 시나리오 1회 실행, 브로커 없이 리스너를 직접 호출했다.

| 시나리오 | 테스트 exec에 들어감 | 실제로 간 곳 |
|---|---|---|
| 순차, Spring `@Scheduled` | 아니오 | `_single-active` (테스트에는 `droppedProbes`만) |
| 병렬 2개, Spring `@Scheduled` | 아니오 | `_ambiguous` |
| 순차·병렬, Kafka 레코드 리스너 + 헤더 | 예 | — |
| 순차, Kafka **배치** 리스너 + 헤더 | 아니오 | `_single-active` |
| 병렬 2개, Kafka **배치** 리스너 + 헤더 | 아니오 | `_ambiguous` |
| Brave, 스케줄러가 새 trace 생성 | 아니오 | 별도 `<traceId>.exec` (테스트와 매핑 불가) |
| Brave, 스케줄러에 span 없음 | 아니오 | `_ambiguous` |

원인은 두 가지다.

1. **배치 리스너는 위빙 대상이 아니다.** `MessagingInboundActivator.onMessageMethods()`는 첫 인자가
   `ConsumerRecord`/`Message`인 `onMessage`만 잡는다. 배치는 `List<ConsumerRecord>`를 받는다.
2. **스케줄 실행에는 테스트 식별 값을 실어 올 운반체가 없다.** 시계가 실행을 시작시키므로 헤더도
   부모 trace도 없다. 컨텍스트 없는 probe는 `DropAttributor`로 가고, 테스트 exec에는 들어가지 않는다.
   `_single-active` 진단 exec는 JVM 전체에 하나라 테스트별로 나뉘지 않는다.

README의 "배경 스레드 커버리지가 테스트에 귀속돼야 한다면 트레이서 + `traceKeyAutoCreate`"는 요청에서
넘어간 스레드에만 맞고, 스케줄러에는 맞지 않는다(위 표의 Brave 두 행).

## 2. 목표와 비목표

### 목표

- **G1 (메시지):** 메시지에 심은 id로 가르는 기존 방식(`testKeyHeader`)을 배치 리스너까지 넓힌다.
- **G2 (스케줄 캡처):** 스케줄 실행마다 id를 자동 생성해 그 실행의 커버리지를 지정된 위치
  (`<destfile>/_scheduled/`)에 따로 남긴다.
- **G3 (스케줄 귀속):** 테스트의 시간 구간과 겹치는 스케줄 실행의 커버리지를 그 테스트의 exec로 가져온다.
- **G4:** 기능을 켜지 않으면 동작·성능·출력이 지금과 같다. probe 핫패스(`recordCoverage`,
  `TestStore.record`)는 바꾸지 않는다.

### 비목표 (이번 사이클에서 하지 않음)

- SUT가 발행하는 메시지로 테스트 id 옮기기(outbound 전파). 테스트가 직접 메시지를 보내거나,
  앱·트레이서가 헤더를 옮겨 주는 경우만 대상이다.
- 리스너 인터페이스를 거치지 않는 소비자: 직접 `KafkaConsumer.poll()` 루프, Spring Cloud Stream 함수형
  소비자, 리액티브 소비자.
- Spring `@Scheduled`와 Quartz 이외의 스케줄 진입점: `TaskScheduler.schedule(Runnable)` 직접 호출,
  `ScheduledExecutorService`, 리액티브·코루틴 `@Scheduled`.
- 스케줄 실행 안에서 다른 스레드·다른 서비스로 넘어간 작업의 귀속.
- 틱 한 번이 여러 테스트의 데이터를 함께 처리한 경우를 테스트별로 나누는 것(원리상 불가, §7).

## 3. 요구사항

| ID | 요구사항 | 검증 |
|---|---|---|
| BSA-REQ-001 | `testKeyHeader`가 켜져 있으면 Spring Kafka 배치 리스너(`BatchMessageListener` 계열 4종, `List`/`ConsumerRecords` 인자)와 Spring AMQP 배치 리스너(`onMessageBatch(List<Message>[, Channel])`)를 위빙한다 | `MessagingWeaveIT` |
| BSA-REQ-002 | 배치의 헤더 보유 레코드가 모두 같은 키를 가리키면, 리스너 호출 동안 그 테스트 store를 고정(pinned)한다. 호출 뒤 이전 컨텍스트로 되돌린다 | `MessagingAdviceTest`, 포크 E2E |
| BSA-REQ-003 | 배치에 서로 다른 키가 2개 이상이면, 호출 동안 임시 store에 기록하고 호출이 끝날 때 등록된 각 테스트 store에 OR 병합한다(공유 귀속). 해당 테스트 사이드카에 `sharedBatches`를 기록하고 `mixedBatches` 메트릭을 올린다 | `MessagingAdviceTest`, 포크 E2E |
| BSA-REQ-004 | 헤더가 하나도 없는 배치는 지금처럼 소비 스레드의 컨텍스트를 그대로 둔다. 헤더는 있으나 등록된 키가 하나도 없으면 차단(blocked)한다. 안전하지 않은 키는 `unsafeTestKeys`로 집계한다 | `MessagingAdviceTest` |
| BSA-REQ-010 | `scheduleCapture=true`일 때 Spring `ScheduledMethodRunnable.run()`과 Quartz `Job.execute(JobExecutionContext)`를 위빙한다. 기본값 false에서는 아무것도 위빙하지 않는다 | `ScheduleWeaveIT` |
| BSA-REQ-011 | 스케줄 실행에 진입할 때 스레드에 컨텍스트가 없거나, 있더라도 트레이서 scope가 방금 만든 store(`keySource`가 정확히 `trace`)이면 실행 전용 store를 만들어 고정하고, 끝나면 이전 상태로 되돌린다. 고정·차단 상태이거나 그 밖의 컨텍스트(제어 평면·헤더·baggage·요청 진입)가 있으면 아무것도 하지 않는다(테스트 스레드에서 잡을 직접 부른 경우 그 테스트 귀속 유지) | `ScheduledRunRecorderTest`, `ScheduleWeaveIT` |
| BSA-REQ-012 | 실행 전용 store는 레지스트리 밖에 둔다. `DropAttributor`의 활성 테스트 수, `maxStores`, reaper에 영향을 주지 않는다 | `ScheduledRunRecorderTest` |
| BSA-REQ-013 | 실행이 끝나면 커버리지 모양(클래스별 probe 비트의 해시)을 계산한다. 처음 보는 모양이면 `_scheduled/<job>-<shape>.exec`를 쓴다(임시 파일 → 원자적 이동). 이미 있는 모양이면 파일을 쓰지 않는다 | `ScheduledRunRecorderTest` |
| BSA-REQ-014 | 실행 구간을 색인에 남긴다. 같은 잡·같은 모양이고 앞 실행과의 간격이 `scheduleCoalesceGapMillis` 이하면 한 구간으로 잇는다. 색인은 메모리(최근 65,536구간)와 `_scheduled/runs-<pid>-<nonce>.tsv`에 둔다. 파일은 1초 주기·제어 평면 stop·종료 훅에서 덧붙인다 | `ScheduledRunRecorderTest` |
| BSA-REQ-015 | 모양 수가 JVM당 상한(1,024)을 넘으면 그 잡의 새 모양은 잡별 overflow 모양 하나에 합친다(과귀속 방향). `scheduledShapeOverflow` 메트릭을 올린다 | `ScheduledRunRecorderTest` |
| BSA-REQ-020 | 제어 평면 stop과 `CoverageControl.deactivate`에서, 스케줄 귀속 대상 테스트는 `[store 시작, 지금]`과 겹치는 스케줄 구간의 모양을 store에 OR 병합한 뒤 flush한다. 실행 중인 스케줄 실행은 현재 스냅샷을 병합한다 | `ScheduledAttributionTest`, 포크 E2E |
| BSA-REQ-021 | 귀속 대상: 기본(`scheduleAttribution=optin`)은 스스로 표시한 테스트만이다. 표시 방법은 `start?scheduled=true`, `CoverageControl.claimScheduled(testId)`, 테스트킷 `@CoversScheduled`다. `scheduleAttribution=all`이면 stop되는 모든 테스트가 대상이다 | `ScheduledAttributionTest`, `ControlEndpointTest` |
| BSA-REQ-022 | 스케줄 커버리지를 받은 테스트의 사이드카에 `scheduledRuns`(병합한 구간 수), `scheduledShapes`, 색인이 잘려 구간 앞부분을 못 본 경우 `scheduledRunsTruncated=true`를 기록한다. 0이면 필드를 쓰지 않는다 | `ScheduledAttributionTest` |
| BSA-REQ-030 | `TraceMergeMain`에 `--test-windows <tsv>`와 `--schedule-slack-ms <ms>`(기본 0)를 추가한다. 서비스 디렉터리의 `_scheduled/` 색인을 읽어, 각 테스트 구간과 겹치는 모양 exec를 그 서비스의 `<testId>.exec`에 병합한다. 옵션이 없으면 지금과 같다 | `TraceMergeMainTest`, `ScheduledWindowMergerTest` |
| BSA-REQ-031 | 테스트킷은 `-Dpjacoco.test-windows=<파일>`이 있으면 스케줄 귀속 대상 테스트의 `시작<TAB>끝<TAB>testId`를 한 줄씩 덧붙인다 | `PjacocoTest` |
| BSA-REQ-040 | 새 기능을 모두 끈 기본 설정에서 기존 테스트 전부가 그대로 통과한다. `HotPathGuardTest` 해시는 바뀌지 않는다 | 전체 회귀 |
| BSA-REQ-041 | 새 advice와 recorder는 어떤 경우에도 애플리케이션 스레드로 예외를 던지지 않는다. 위빙 실패는 경고 후 계속한다 | `ScheduleWeaveIT`, 단위 테스트 |

## 4. 설계

### 4.1 공통 기반: `TestStore.mergeFrom`

두 기능 모두 "다른 곳에서 모은 probe를 테스트 store에 OR 병합"이 필요하다. `TestStore`에 비-핫패스
메서드를 하나 추가한다.

```java
/** OR-merge a snapshot into this store. Not on the probe hot path. */
public void mergeFrom(Map<Long, ClassProbes> snapshot)
```

- 같은 classId가 있으면 길이가 같은 probe 배열끼리 OR한다. 길이가 다르면(클래스 재정의) 건너뛴다.
- 없으면 복사해 넣는다. `firstProbeAtMillis`가 0이면 채운다. reaper가 활동으로 보도록 `writes`를 올린다.
- `record()`는 바꾸지 않는다. 핫패스에 분기가 추가되지 않는다.

### 4.2 배치 리스너 (G1)

**위빙.** `MessagingInboundActivator`에 배치용 매처를 추가한다.

| 타입 | 메서드 | 첫 인자 |
|---|---|---|
| `org.springframework.kafka.listener.BatchMessageListener` 계열 (`GenericMessageListener` 상속) | `onMessage` | `java.util.List` 또는 `org.apache.kafka.clients.consumer.ConsumerRecords` |
| `org.springframework.amqp.core.BatchMessageListener` | `onMessageBatch` | `java.util.List` |
| `org.springframework.amqp.rabbit.listener.api.ChannelAwareBatchMessageListener` | `onMessageBatch` | `java.util.List` |

`@KafkaListener` 배치는 `BatchMessagingMessageListenerAdapter`를 거치므로 어댑터가 잡힌다. 브리지·합성
메서드와 JDK·JaCoCo·ASM·에이전트 타입은 기존 규칙대로 제외한다. 첫 인자가 `List`인 `onMessage`는
Kafka 배치 리스너 타입에서만 잡는다(다른 리스너의 우연한 `List` 인자를 건드리지 않기 위해서다).

**결정 로직.** `MessagingAdvice.activateBatch(Object batch)`:

1. `batch`를 `Iterable`로 돌며 각 원소에서 기존 `readHeader`로 키를 읽는다. 순서를 지킨 중복 없는 키
   집합을 만든다.
2. 키가 0개: `null`을 돌려준다(아무것도 바꾸지 않음, BSA-REQ-004).
3. 각 키를 `TestKeys.isSafeExternalKey` → `registry.active(key, "header")`로 store에 대응시킨다.
4. 대응된 store가 0개: `setBlocked()` (기존 단건 규칙과 같음).
5. 서로 다른 키가 1개이고 store가 있으면: `setPinned(store)`.
6. 서로 다른 키가 2개 이상: 레지스트리 밖 임시 `TestStore`를 만들어 `setPinned`한다. 종료 시
   `snapshot()`을 대응된 각 store에 `mergeFrom`하고 `recordSharedBatch()`를 호출한다.

종료(`deactivateBatch`)는 예외 여부와 무관하게 병합 후 이전 컨텍스트를 복원한다.

**6번을 공유 귀속으로 한 이유.** 병렬 실행에서는 한 poll에 여러 테스트의 레코드가 섞이는 것이 보통이다.
섞인 배치를 버리면 배치가 우연히 한 테스트 것일 때만 귀속돼 exec가 실행마다 달라진다. 공유 귀속은 각
테스트가 자기 레코드 처리분을 항상 받는다(다른 테스트 처리분이 더 붙을 수 있다). TIA에서는 누락이
과선택보다 위험하다. 대가는 테스트별 커버리지의 정밀도이며, `sharedBatches`로 드러낸다. → **결정 D1**

### 4.3 스케줄 캡처 (G2)

새 패키지 `io.pjacoco.agent.schedule`.

**위빙 (`ScheduleInboundActivator`, `scheduleCapture=true`일 때만).**

| 대상 | 메서드 | 잡 이름 |
|---|---|---|
| `org.springframework.scheduling.support.ScheduledMethodRunnable` | `run()` | `getMethod()`의 `<선언 클래스>#<메서드>` |
| `org.quartz.Job` 구현체 (추상 아님) | `execute(JobExecutionContext)` | `quartz-<JobDetail 키>`, 못 읽으면 구현 클래스 이름 |

잡 이름은 리플렉션으로 읽는다(에이전트는 Spring·Quartz에 컴파일·런타임 의존이 없다). 파일 이름으로 쓸 수
있게 `[A-Za-z0-9._$#-]` 밖의 문자는 `_`로 바꾸고 120바이트로 자른다.

**실행 수명주기 (`ScheduledRunRecorder`).**

```
begin(jobName):
  pinned면 → null (아무것도 안 함)
  prev = CoverageContext.get()
  prev가 있고 prev.keySource()가 "trace"가 아니면 → null   // 테스트·요청의 컨텍스트는 그대로 둔다
  store = new TestStore(jobName, now, null)                 // 레지스트리 밖
  inFlight에 등록, CoverageContext.setPinned(store)
  return Run(jobName, store, startMillis, prev)

end(run):
  CoverageContext.restore(run.prev, false)
  inFlight에서 제거
  snapshot = store.snapshot(); 비었으면 끝
  shape = sha1(정렬된 classId + probe 비트)[0..12)
  처음 보는 (job, shape)면: 메모리에 보관 + `_scheduled/<job>-<shape>.exec` 쓰기
  색인에 구간 추가(4.3.1)
```

- **트레이서 scope를 넘겨받는 이유:** OTel javaagent의 스케줄링 계측은 `ScheduledMethodRunnable.run()`
  **바깥**에서 새 root span의 scope를 연다. 그러면 진입 시점에 이미 `TraceScopeBridge.enter`가 만든
  traceId store가 컨텍스트에 있다. 이 store는 `keySource`가 `trace` 하나뿐이다(요청 스레드의 store는
  `ServletAdvice`가 `otel`·`brave`·`baggage`·`header`를, 테스트 스레드의 store는 `control`을 남긴다).
  이 경우에만 넘겨받아 고정하고, 끝나면 원래 store로 되돌린다. 넘겨받은 traceId store는 비어 있는 채
  레지스트리에 남아 reaper가 빈 exec로 flush한다(지금도 계측 코드를 실행하지 않은 trace는 빈 exec가
  된다. 빈 store의 flush를 생략하는 정리는 후속 과제로 둔다).
- **고정(pinned)하는 이유:** Spring 6.1+의 observation과 Sleuth는 `run()` 안에서 새 trace scope를 연다. 고정하지 않으면
  `TraceScopeBridge.enter`가 컨텍스트를 traceId store로 바꿔, 실행의 커버리지가 테스트와 매핑할 수 없는
  `<traceId>.exec`로 간다. 고정하면 트레이서 유무와 관계없이 `_scheduled/`로 모인다.
- **모양 단위로 파일을 쓰는 이유:** 실행마다 파일을 쓰면 파일 수가 `실행 시간 / 주기`다. 1초 주기 잡 하나가
  10분에 exec 600개와 사이드카 600개를 만든다. 스케줄 실행은 "할 일 없음"과 "일함" 같은 소수의 모양을
  반복하므로, 모양당 파일 하나와 구간 색인으로 같은 정보를 담는다. → **결정 D3**
- **모양 exec의 내용:** 세션 id는 파일 stem, 시각은 그 모양을 처음 본 실행의 시작·끝이다. 사이드카
  JSON은 쓰지 않는다(색인이 그 역할을 한다).
- **상한:** 모양은 JVM당 1,024개까지다. 넘으면 그 잡의 새 모양을 `<job>-overflow` 하나에 OR로 합치고
  파일을 다시 쓴다(BSA-REQ-015).

#### 4.3.1 구간 색인

구간 = `(startMillis, endMillis, execStem)`.

- **잇기:** 같은 잡의 직전 구간과 모양이 같고 `새 시작 − 직전 끝 ≤ scheduleCoalesceGapMillis`(기본
  1000)면 직전 구간의 끝만 늘린다. 20ms 주기로 같은 일을 반복하는 잡은 구간 하나로 남는다. 주기가 간격
  기준보다 긴 잡은 실행마다 구간 하나다.
- **잇기의 오차:** 두 실행 사이의 빈 시간에 완전히 들어가는 테스트도 그 모양을 받는다. 오차는 간격 기준
  이하의 시간이고, 붙는 것은 바로 앞뒤에 실행된 같은 모양이다.
- **메모리:** 최근 65,536구간의 링이다. 넘쳐서 밀려난 가장 최근 구간의 끝 시각을 `truncatedBefore`로
  기억한다.
- **파일:** `runs-<pid>-<nonce>.tsv`, 한 줄에 `start<TAB>end<TAB>execStem`. 덧붙이기만 한다. 이어진
  구간은 끝 시각이 늘어난 줄이 다시 쓰인다. 읽는 쪽은 "어느 줄이든 겹치면 그 모양을 포함"으로 해석하므로
  중복 줄은 무해하다. 쓰는 시점은 1초 주기 데몬 스레드(`pjacoco-sched-flush`), 제어 평면 stop, 종료
  훅이다. 줄 수 상한은 1,000,000이고 넘으면 경고 1회 후 파일 기록을 멈춘다(메모리 색인은 계속 동작).

### 4.4 스케줄 귀속 (G3)

**겹침 규칙.** 구간 `[s, e]`와 테스트 구간 `[ts, te]`가 `s ≤ te && e ≥ ts`면 겹친다.

#### 4.4.1 에이전트 안에서 (제어 평면 · 인-프로세스)

에이전트가 테스트의 시작·끝과 스케줄 구간을 같은 시계로 안다. 시계 차이 문제가 없다.

- 대상 표시: `TestStore`에 `claimsScheduled` 플래그를 둔다.
  - `POST /__coverage__/test/start?testId=..&scheduled=true`
  - `CoverageControl.claimScheduled(String testId)` (추가 메서드. 기존 `activate`/`deactivate` 서명은
    그대로 둔다. 구버전 에이전트에는 없으므로 테스트킷은 리플렉션 조회 실패를 무시한다)
  - 에이전트 옵션 `scheduleAttribution=all`이면 플래그와 무관하게 모든 테스트가 대상이다.
- 병합 시점: `TestStoreRegistry`의 `closeForStop`과 `stopUnlessEmpty`에서 store를 꺼낸 직후, 빈 store
  판정 **전**에 `ScheduleAttribution.mergeInto(store, store.startedAtMillis(), now)`를 호출한다.
  레지스트리는 `ScheduleAttribution` 인터페이스(널 가능)만 안다.
- `mergeInto`는 메모리 색인에서 겹치는 구간의 모양을 `store.mergeFrom`하고, 실행 중인 실행의 현재
  스냅샷도 병합한다. 병합한 구간 수·모양 수·잘림 여부를 store에 남겨 사이드카에 쓴다.
- trace 모드의 idle flush(reaper)와 cap 축출에서는 병합하지 않는다. 그 store는 테스트가 아니라 traceId
  이고, 테스트 구간을 에이전트가 모른다. 이 경우는 4.4.2로 처리한다.

#### 4.4.2 리포트 시점 (trace 모드 · 분산)

`TraceMergeMain`에 옵션을 추가한다.

```
--test-windows <tsv>        # 줄마다: startMillis<TAB>endMillis<TAB>testId
--schedule-slack-ms <ms>    # 테스트 구간을 앞뒤로 넓힌다. 기본 0
```

- 기존 병합(`TraceCoverageMerger`)이 끝난 뒤, 서비스 디렉터리마다 `_scheduled/runs-*.tsv`를 모두 읽는다.
- 각 테스트 구간과 겹치는 줄의 `execStem`을 모아 `_scheduled/<execStem>.exec`를 읽고, 리포트의
  `<service>/<testId>.exec`에 OR 병합한다. 파일이 없으면 새로 만든다.
- `testId`는 `TestIdNormalizer.normalize`를 거쳐 trace-map의 값과 같은 문자열이 되게 한다.
- 구간 시각은 러너 시계, 색인 시각은 SUT 시계다. 호스트가 다르면 어긋나므로 `--schedule-slack-ms`로
  보정한다. 같은 호스트(docker-compose 등)에서는 0이면 된다.
- `TraceCoverageMerger`는 최상위 `*.exec`만 읽으므로 `_scheduled/`의 모양 exec가 테스트로 잘못 세어지지
  않는다.

#### 4.4.3 테스트킷

- `testkit-core`: `Pjacoco.start(testId, shardId, boolean scheduled)` 추가(기존 2인자는 `false`로 위임).
  `Pjacoco.stop`은 `scheduled`로 시작한 테스트에 대해 `-Dpjacoco.test-windows`가 있으면 구간 한 줄을
  덧붙인다(동기화 + append, 탭·개행이 든 testId는 건너뜀).
- `testkit-core`: `InProcessBridge.claimScheduled(testId)` 추가.
- `testkit-junit5`: `@CoversScheduled`(클래스·메서드). `PjacocoExtension`과 `PjacocoInProcessExtension`이
  이를 읽어 위 API를 호출한다.
- JUnit 4는 코어 API를 직접 부르거나 `scheduleAttribution=all`을 쓴다(전용 규칙은 이번에 만들지 않는다).

### 4.5 옵션 · 메트릭 · 출력

**에이전트 옵션 (`KNOWN_KEYS` 26 → 29).**

| 옵션 | 기본값 | 의미 |
|---|---|---|
| `scheduleCapture` | `false` | 스케줄 진입점 위빙과 `_scheduled/` 기록 |
| `scheduleAttribution` | `optin` | `optin`: 표시한 테스트만 병합. `all`: stop되는 모든 테스트에 병합 |
| `scheduleCoalesceGapMillis` | `1000` | 같은 잡·같은 모양의 구간을 잇는 최대 간격 |

배치 리스너는 새 옵션 없이 `testKeyHeader`를 따른다.

**메트릭 (`Metrics.summary`에 덧붙임, 기존 키 이름·순서 유지).**
`mixedBatches`, `scheduledRuns`, `scheduledShapes`, `scheduledShapeOverflow`, `scheduledRunsMerged`.

**출력 구조.**

```
<destfile>/
  <testId>.exec / <testId>.json        # 사이드카에 scheduledRuns·scheduledShapes·sharedBatches (있을 때만)
  _scheduled/
    <job>-<shape>.exec                 # 모양당 하나
    runs-<pid>-<nonce>.tsv             # 구간 색인
  _diagnostics/ ...                    # 기존
```

`TraceCoverageMerger`와 테스트킷·플러그인은 `_scheduled/`를 최상위 테스트 exec로 취급하지 않는다(하위
디렉터리라 기존 스캔에 걸리지 않는다).

### 4.6 스레드 안전과 실패 격리

- `ScheduledRunRecorder`의 모양 맵은 `ConcurrentHashMap`, 색인과 파일 쓰기는 recorder 락 하나로 보호한다.
  락은 실행 종료 시 한 번만 잡는다(probe 경로에서는 잡지 않는다).
- advice 진입·종료는 `suppress = Throwable.class`이고, recorder의 공개 메서드는 모든 `Throwable`을
  삼키고 `swallowedExceptions`를 올린다.
- 파일 쓰기 실패는 경고 후 메모리 색인만으로 계속한다(에이전트 안 귀속은 그대로 동작).

## 5. 결정이 필요한 항목

| # | 질문 | 이 문서의 선택 | 대안 |
|---|---|---|---|
| D1 | 키가 섞인 배치 | 등장한 모든 테스트에 공유 귀속 | 아무에게도 주지 않고 `_ambiguous` (정밀하나 병렬에서 실행마다 결과가 달라짐) |
| D2 | 시간 구간이 겹치는 스케줄 테스트가 둘 | 둘 다에 병합 (과선택 있음, 누락 없음). 정밀도가 필요하면 `@ResourceLock`으로 스케줄 테스트끼리 직렬화 | 겹치면 병합하지 않음 |
| D3 | 스케줄 exec의 단위 | 모양당 파일 하나 + 구간 색인 | 실행당 파일 하나 (단순하나 파일 수 = 실행 시간/주기) |
| D4 | 귀속 대상 기본값 | 표시한 테스트만 (`optin`) | 모든 테스트 (`all`): 누락은 없으나 짧은 주기 잡의 빈 틱이 모든 테스트에 붙음 |
| D5 | AMQP 배치 리스너 포함 여부 | 포함 (같은 advice, 매처 2줄) | Kafka만 하고 후속으로 미룸 |

## 6. 대안 검토

- **활성 테스트가 1개일 때 컨텍스트 없는 probe를 그 테스트에 직접 기록** (`DropAttributor` n==1 분기
  변경): 기각. trace 모드에서는 traceId store가 idle 30초 + 유예 10초 동안 활성으로 남아 n==1이 거의
  성립하지 않는다(실측: 테스트가 하나인데 `_ambiguous`로 감). 다른 테스트를 전부 멈춰야 하고, 스케줄과
  무관한 배경 스레드의 코드까지 붙는다.
- **트레이서가 만든 `<traceId>.exec`를 그대로 스케줄 실행 exec로 사용:** 기각. 트레이서와 버전에 따라
  스케줄 실행에 trace가 있을 수도 없을 수도 있다. 파일 수가 실행 수에 비례한다. 스케줄 실행과 다른 고아
  trace를 구분할 수 없다.
- **핫패스에서 여러 store로 동시 기록(fan-out store):** 기각. `TestStore.record`에 분기가 추가된다.
  호출이 끝날 때 병합하는 방식으로 같은 결과를 얻는다.

## 7. 한계

- **일괄 처리 잡:** 틱 한 번이 테스트 A와 B의 데이터를 함께 처리하면 그 실행은 나눌 수 없다. 구간이
  겹치는 스케줄 테스트 모두에 붙는다.
- **빈 틱:** 할 일이 없는 틱의 커버리지도 구간이 겹치면 붙는다. `optin` 기본값으로 범위를 스케줄 테스트로
  좁힌다.
- **오래 도는 실행:** 실행이 끝나야 모양이 확정된다. 에이전트 안 귀속은 실행 중 스냅샷을 병합하지만,
  리포트 시점 귀속은 끝나지 않은 실행을 종료 훅에서만 본다.
- **실행이 넘긴 작업:** 스케줄 실행이 executor·메시지·HTTP로 넘긴 작업은 스케줄 store로 가지 않는다.
- **테스트 구간 이후의 실행:** 테스트는 스케줄 실행이 일어날 때까지 스스로 기다려야 한다(Awaitility 등).
  stop 이후에 시작된 실행은 그 테스트에 붙지 않는다.
- **색인 보존:** 메모리 색인은 최근 65,536구간이다. 그보다 오래된 구간에 걸친 테스트는
  `scheduledRunsTruncated`로 표시된다.
- **검증 범위:** 위빙 대상은 통합 테스트의 라이브러리 버전(Spring 5.3, Spring Kafka 2.9, Spring AMQP 2.4,
  Quartz 2.3)으로만 확인한다. Spring 6.1+의 `ScheduledMethodRunnable` 내부 observation과의 상호작용은
  고정(pinned) 규칙으로 설계했으나 이번 사이클에서 실행으로 확인하지 않는다.

## 8. 테스트 전략

| 층 | 대상 | 방법 |
|---|---|---|
| 단위 (`agent/src/test`) | `TestStore.mergeFrom`, `MessagingAdvice.activateBatch`, `ScheduledRunRecorder`(모양·잇기·상한·색인 파일), `ScheduleAttribution` 병합, `ScheduledWindowMerger`, 옵션·메트릭 | 가짜 시계 주입, 임시 디렉터리 |
| 통합 (`integrationTest`) | 실제 Spring Kafka/AMQP 배치 리스너 타입과 `ScheduledMethodRunnable`·Quartz `Job` 위빙 | ByteBuddy self-attach, 기존 `MessagingWeaveIT` 방식 |
| 포크 E2E (`e2e` 태그) | 실제 shaded jar를 붙인 자식 JVM에서 순차·병렬 `@Scheduled`, Kafka 배치(단일 키·섞인 키) | 1장의 실험을 회귀 테스트로 옮김. 옵션을 끄면 실패하는지 확인 |
| 회귀 | 기본 설정에서 기존 스위트 전체 | `./gradlew :agent:test :agent:integrationTest :agent:e2eTest` |
