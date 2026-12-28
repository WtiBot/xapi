package xapi.jre.model

import spock.lang.Specification
import spock.lang.TempDir
import xapi.model.api.ModelKey
import xapi.model.content.ModelText
import xapi.util.api.SuccessHandler

import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

import static java.nio.charset.StandardCharsets.UTF_8

class LegacyWriteGuardSpec extends Specification {
    @TempDir Path root

    def 'constructors without a guard preserve real provider writes and existing conditional acknowledgments'() {
        given:
        def store = new FileModelTransactionStore(root)
        def provider = provider(store)
        def target = model(provider, 'plain', 'first')

        expect:
        created(provider, target).created
        !created(provider, model(provider, 'plain', 'ignored')).created
        saved(provider, model(provider, 'plain', 'edited')).text == 'edited'
        created(provider, target).model.text == 'edited'
        !store.isProtected(provider.transactionKey(target.key))

        cleanup:
        store?.close()
    }

    def 'a trusted reservation guards actual legacy persist, deletion and both conditional-create decisions'() {
        given:
        def reserved = new ModelStoreKey('private-reservation', 'authority/reservation/owner')
        def seen = []
        def blocked = [] as Set
        def store = FileModelTransactionStore.withLegacyWriteGuard(root, { owner, key ->
            assert Thread.holdsLock(owner)
            seen << [key.canonicalKey(), key.relativePath()]
            if (owner.read(reserved).exists() && blocked.contains(key.canonicalKey())) {
                throw new FileModelTransactionStore.Conflict('Reserved identity')
            }
        })
        def provider = provider(store)
        def existing = model(provider, 'held', 'before')
        def absent = model(provider, 'vacant', 'missing')
        def existingKey = provider.transactionKey(existing.key)
        def absentKey = provider.transactionKey(absent.key)
        blocked.addAll([existingKey.canonicalKey(), absentKey.canonicalKey()])
        assert saved(provider, existing).text == 'before'
        def old = store.read(existingKey).value()
        def receipt = store.commit(reserve(reserved))
        assert receipt.revision() == store.commit(reserve(reserved)).revision()

        expect:
        failure { saved(provider, model(provider, 'held', 'would replace')) } instanceof FileModelTransactionStore.Conflict
        failure { deleted(provider, existing.key) } instanceof FileModelTransactionStore.Conflict
        failure { created(provider, model(provider, 'held', 'no existing-image disclosure')) } instanceof FileModelTransactionStore.Conflict
        failure { created(provider, absent) } instanceof FileModelTransactionStore.Conflict
        failure { saved(provider, absent) } instanceof FileModelTransactionStore.Conflict
        Arrays.equals(store.read(existingKey).value(), old)
        !store.read(absentKey).exists()
        created(provider, model(provider, 'neighbor', 'ok')).created
        seen.contains([existingKey.canonicalKey(), existingKey.relativePath()])
        seen.contains([absentKey.canonicalKey(), absentKey.relativePath()])

        cleanup:
        store?.close()
    }

    def 'guard work and the ensuing create share a gate with a competing guarded reservation transaction'() {
        given:
        def reserved = new ModelStoreKey('private-reservation', 'authority/reservation/owner')
        def entered = new CountDownLatch(1)
        def release = new CountDownLatch(1)
        def competing = new CountDownLatch(1)
        def store = FileModelTransactionStore.withLegacyWriteGuard(root, { owner, key ->
            assert Thread.holdsLock(owner)
            assert !owner.read(reserved).exists()
            entered.countDown()
            assert release.await(5, TimeUnit.SECONDS)
        })
        def provider = provider(store)
        def candidate = model(provider, 'racing', 'new')
        def target = provider.transactionKey(candidate.key)
        def expected = [new ModelReadCondition(reserved, store.read(reserved)),
                        new ModelReadCondition(target, store.read(target))]
        def workers = Executors.newFixedThreadPool(2)
        def generic = workers.submit({ created(provider, candidate) } as java.util.concurrent.Callable)
        assert entered.await(5, TimeUnit.SECONDS)
        def managed = workers.submit({
            competing.countDown()
            store.commitIfUnchanged(reserve(reserved), expected)
        } as java.util.concurrent.Callable)
        assert competing.await(5, TimeUnit.SECONDS)

        when:
        release.countDown()
        def result = generic.get(5, TimeUnit.SECONDS)
        managed.get(5, TimeUnit.SECONDS)

        then:
        def denied = thrown(ExecutionException)
        denied.cause instanceof FileModelTransactionStore.Conflict
        result.created
        store.read(target).exists()
        !store.read(reserved).exists()
        store.receipt('board', 'reserve') == null

        cleanup:
        release?.countDown()
        workers?.shutdownNow()
        store?.close()
    }

    def 'a guard may read reentrantly but cannot mutate, recover or close its owner'() {
        given:
        def reserved = new ModelStoreKey('private-reservation', 'authority/reservation/owner')
        def failures = []
        def store = FileModelTransactionStore.withLegacyWriteGuard(root, { owner, key ->
            assert Thread.holdsLock(owner)
            assert !owner.read(key).exists()
            failures << directFailure { owner.commit(reserve(reserved)) }
            failures << directFailure { owner.legacyWriteScope(reserved) { throw new AssertionError('nested write called') } }
            failures << directFailure { owner.createIfAbsent(reserved, [1] as byte[]) }
            failures << directFailure { owner.recover() }
            failures << directFailure { owner.close() }
        })
        def provider = provider(store)

        expect:
        created(provider, model(provider, 'outer', 'allowed')).created
        failures.size() == 5
        failures.every { it.message.contains('Cannot mutate or close') }
        !store.read(reserved).exists()
        store.commit(reserve(reserved)).revision() > 0

        cleanup:
        store?.close()
    }

    private static ModelServiceJre provider(FileModelTransactionStore store) {
        def service = new ModelServiceJre() {
            @Override protected void dispatchFileOperation(Runnable operation) { operation.run() }
        }
        service.attachTransactionStore(store)
        service.register(ModelText)
        service
    }

    private static ModelText model(ModelServiceJre provider, String id, String text) {
        def result = provider.create(ModelText)
        result.key = provider.newKey('legacy', 'text', id).setKeyType(ModelKey.KEY_TYPE_STRING)
        result.text = text
        result
    }

    private static ModelTransaction reserve(ModelStoreKey key) {
        new ModelTransaction('fixture-reservation', 'fixture-policy', 'board', 'reserve',
                [new ModelMutation(key, ModelMutation.MUST_NOT_EXIST, 'reserved'.getBytes(UTF_8))])
    }

    private static Object created(ModelServiceJre provider, ModelText candidate) {
        await { provider.createIfAbsent(candidate, it) }
    }

    private static ModelText saved(ModelServiceJre provider, ModelText candidate) {
        await { provider.persist(candidate, it) } as ModelText
    }

    private static Object deleted(ModelServiceJre provider, ModelKey key) {
        await { provider.delete(key, it) }
    }

    private static Object await(Closure call) {
        def result = new CompletableFuture<>()
        call(SuccessHandler.handler({ result.complete(it) }, { result.completeExceptionally(it) }))
        result.get(5, TimeUnit.SECONDS)
    }

    private static Throwable failure(Closure call) {
        try { call.call() }
        catch (ExecutionException denied) { return denied.cause }
        throw new AssertionError('Provider unexpectedly acknowledged the write')
    }

    private static IOException directFailure(Closure call) {
        try { call.call() }
        catch (IOException denied) { return denied }
        throw new AssertionError('Guard unexpectedly reentered a mutating operation')
    }
}
