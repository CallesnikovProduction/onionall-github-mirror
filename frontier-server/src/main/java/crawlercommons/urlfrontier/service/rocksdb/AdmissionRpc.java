// SPDX-License-Identifier: Apache-2.0
package crawlercommons.urlfrontier.service.rocksdb;
import com.google.gson.*;
import com.google.protobuf.*;
import crawlercommons.urlfrontier.URLFrontierGrpc;
import io.grpc.*;
import io.grpc.protobuf.ProtoUtils;
import io.grpc.stub.ServerCalls;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Set;

/**
 * <b>Предоставляет защищённый RPC-доступ к операциям допуска URLFrontier.</b>
 *
 * <p>Объявляет командный gRPC-метод Admission/Command,
 * преобразует запросы между protobuf и JSON и передаёт
 * их на обработку службе RocksDBService.</p>
 *
 * <p>Создаёт перехватчик, который проверяет capability-токен
 * для операций изменения состояния и выдачи резервирований,
 * разрешает установленный набор методов чтения
 * и запрещает административные и неизвестные операции.</p>
 *
 * <p>Не выполняет планирование URL, не управляет очередями
 * и не изменяет постоянное состояние самостоятельно.
 * Проверки предметных ограничений и выполнение команд
 * остаются ответственностью службы Frontier.</p>
 *
 * @author GPT-6.1 Sol
 * @Reviewer: Stephan Kolesnikov
 */
public final class AdmissionRpc {

    /**
     * Полное имя защищённого RPC-метода выполнения
     * команд Admission.
     */
    public static final String METHOD = "onionall.frontier.admission.v1.Admission/Command";

    /**
     * Набор RPC-методов, для которых обязательно
     * предъявление действительного capability-токена.
     *
     * <p>Включает командный метод Admission,
     * добавление URL и получение URL с резервированием.</p>
     */
    private static final Set<String> CAPABILITY_METHODS = Set.of(
            METHOD,
            URLFrontierGrpc.getPutURLsMethod().getFullMethodName(),
            URLFrontierGrpc.getGetURLsMethod().getFullMethodName()
    );

    /**
     * Набор методов основной службы URLFrontier,
     * доступных без capability-токена.
     *
     * <p>Содержит только явно разрешённые операции чтения.
     * Не предоставляет доступ к административным методам.</p>
     */
    private static final Set<String> READ_METHODS = Set.of(
            "GetURLStatus", "ListURLs", "CountURLs", "ListCrawls",
            "ListQueues", "GetStats", "GetActive", "ListNodes"
    ).stream().map(name -> URLFrontierGrpc.SERVICE_NAME + "/" + name)
            .collect(java.util.stream.Collectors.toUnmodifiableSet());

    /**
     * Описание одиночного RPC-метода Admission/Command.
     *
     * <p>Определяет имя метода, тип вызова и преобразование
     * protobuf-сообщений BytesValue для запроса и ответа.
     * Содержимое сообщений представляет собой JSON в UTF-8.</p>
     */
    public static final MethodDescriptor<BytesValue, BytesValue> COMMAND =
            MethodDescriptor
                    .<BytesValue, BytesValue> newBuilder()
                    .setType(MethodDescriptor.MethodType.UNARY)
                    .setFullMethodName(METHOD)
                    .setRequestMarshaller(ProtoUtils.marshaller(
                            BytesValue.getDefaultInstance()
                    ))
                    .setResponseMarshaller(ProtoUtils.marshaller(
                            BytesValue.getDefaultInstance()
                    ))
                    .build();

    /**
     * <b>Создаёт gRPC-службу для выполнения команд Admission.</b>
     *
     * <p>Регистрирует одиночный метод Admission/Command,
     * который принимает JSON в protobuf-обёртке BytesValue.
     * Проверяет кодировку и размер запроса, преобразует
     * содержимое в JsonObject и передаёт команду
     * на выполнение службе RocksDBService.</p>
     *
     * <p>Полученный результат сериализуется в JSON
     * и возвращается клиенту. Ошибки запроса и внутренние
     * ошибки преобразуются в статусы gRPC.</p>
     *
     * <p>Метод не устанавливает проверку полномочий
     * самостоятельно. При регистрации полученной службы
     * необходимо применять перехватчик {@link #guard(String)}.</p>
     *
     * @param service служба RocksDB, выполняющая команды Admission
     * @return описание gRPC-службы с обработчиком команд
     */
    public static ServerServiceDefinition bind(RocksDBService service) {
        return ServerServiceDefinition
                .builder("onionall.frontier.admission.v1.Admission")
                .addMethod(
                        COMMAND,
                        ServerCalls.asyncUnaryCall((request,observer) -> {
                            BytesValue reply = null;
                            Status rejection = null;
                            try {
                                if (!request.getValue().isValidUtf8() || request.getValue().size() > 32768) {
                                    throw new IllegalArgumentException("Require bounded UTF8 command");
                                }
                                JsonElement parsed = JsonParser.parseString(request.getValue().toStringUtf8());
                                if (!parsed.isJsonObject()) throw new IllegalArgumentException("Require JSON object");
                                JsonObject result = service.admissionCommand(parsed.getAsJsonObject());
                                byte[] response = result.toString().getBytes(StandardCharsets.UTF_8);
                                // State pages already budget 60000 bytes to fit the clients' 64KiB envelope.
                                if (response.length > 65536) {
                                    rejection = Status.RESOURCE_EXHAUSTED.withDescription("Admission response limit64KiB");
                                } else {
                                    reply = BytesValue.of(ByteString.copyFrom(response));
                                }
                            } catch (IllegalArgumentException | JsonParseException rejected) {
                                rejection = Status.INVALID_ARGUMENT.withDescription("Admission request rejected");
                            } catch (RuntimeException failed) {
                                org.slf4j.LoggerFactory.getLogger(AdmissionRpc.class).error("Admission command failed", failed);
                                rejection = Status.INTERNAL.withDescription("Admission command failed");
                            }
                            // Delivery is a transport responsibility: never reinterpret callback failures
                            // as command errors or send a second terminal event after completion/error.
                            if (rejection != null) {
                                observer.onError(rejection.asRuntimeException());
                                return;
                            }
                            observer.onNext(reply);
                            observer.onCompleted();
                        })
                )
                .build();
    }

    /**
     * <b>Создаёт перехватчик проверки полномочий для RPC-вызовов Frontier.</b>
     *
     * <p>Требует действительный capability-токен для методов
     * Admission/Command, PutURLs и GetURLs. Токен извлекается
     * из заголовка x-onionall-admission-token и сравнивается
     * с серверным значением через {@code MessageDigest.isEqual()}.</p>
     *
     * <p>Разрешает без токена только явно перечисленные методы
     * чтения основной службы URLFrontier. Административные
     * и неизвестные методы отклоняются независимо
     * от наличия правильного токена.</p>
     *
     * <p>Проверка выполняется при открытии RPC-вызова.
     * Перехватчик не реализует отзыв полномочий
     * внутри уже открытого потока и не заменяет
     * предметные проверки службы RocksDB.</p>
     *
     * @param token серверный capability-токен
     *              длиной от 32 до 256 символов
     * @return перехватчик, применяющий политику доступа
     * @throws IllegalArgumentException если токен отсутствует
     *                                  или имеет недопустимую длину
     */
    public static ServerInterceptor guard(String token) {
        if (token == null || token.length() < 32 || token.length() > 256 ||
                token.chars().anyMatch(value -> value < 0x20 || value > 0x7e)) {
            throw new IllegalArgumentException("Require ONIONALL_ADMISSION_TOKEN32..256 printable ASCII characters");
        }
        byte[] expected = token.getBytes(StandardCharsets.US_ASCII);

        return new ServerInterceptor() {
            // Capability is immutable for this server lifetime. Authorization is checked
            // once when a stream opens; rotation requires draining/restarting the server.
            // There is no per-stream token revocation or extra worker/operator role.

            /**
             * <b>Проверяет право клиента на выполнение входящего RPC-вызова.</b>
             *
             * <p>Определяет вызываемый метод и применяет соответствующее
             * правило доступа. Для защищённых операций проверяет токен,
             * для разрешённых чтений проверяет принадлежность основной
             * службе URLFrontier, остальные вызовы отклоняет.</p>
             *
             * <p>При отказе закрывает вызов со статусом {@code PERMISSION_DENIED}
             * и не передаёт его обработчику. При успешной проверке
             * делегирует выполнение следующему звену обработки.</p>
             *
             * @param call входящий RPC-вызов
             * @param headers метаданные запроса, включая токен
             * @param next следующий обработчик вызова
             * @param <Q> тип сообщения запроса
             * @param <S> тип сообщения ответа
             * @return обработчик событий разрешённого или отклонённого вызова
             */
            public <Q, S> ServerCall.Listener<Q> interceptCall(
                    ServerCall<Q, S> call,
                    Metadata headers,
                    ServerCallHandler<Q, S> next
            ) {
                String method = call.getMethodDescriptor().getFullMethodName();

                if (CAPABILITY_METHODS.contains(method)){
                    String offered = headers.get(
                            Metadata.Key.of(
                                    "x-onionall-admission-token",
                                    Metadata.ASCII_STRING_MARSHALLER
                            )
                    );

                    if (offered == null ||
                            !MessageDigest.isEqual(
                                    expected,
                                    offered.getBytes(StandardCharsets.UTF_8))
                    ) {
                        call.close(
                                Status.PERMISSION_DENIED
                                        .withDescription("Frontier capability required"),
                                new Metadata()
                        );
                        return new ServerCall.Listener<>() {
                        };
                    }

                    // Для методов без обязательного токена действует
                    // строгий список разрешённых чтений.
                    // Правильный токен не расширяет полномочия
                    // до административных операций.
                } else {
                    // GetURLs acquires leases and PutURLs mutates scheduling: both are
                    // authenticated above for every crawl ID. Only real legacy reads
                    // remain public. Admin/unknown methods stay denied even with a token.
                    if (!READ_METHODS.contains(method)) {
                        call.close(
                                Status.PERMISSION_DENIED
                                        .withDescription("Administrative mutation disabled on admission candidate"),
                                new Metadata()
                        );
                        return new ServerCall.Listener<>() {
                        };
                    }
                }
                return next.startCall(call,headers);
            }
        };
    }
}
