package xapi.jre.model

import spock.lang.Specification
import xapi.annotation.model.IsModel
import xapi.model.api.Model
import xapi.model.api.ModelManifest
import xapi.model.api.ModelModule
import xapi.model.tools.ModelSerializerDefault

class ModelModuleWireOrderSpec extends Specification {

    @IsModel(modelType = 'zeta')
    interface Zeta extends Model {
        String getLabel()
    }

    @IsModel(modelType = 'alpha')
    interface Alpha extends Model {
        String getLabel()
    }

    @IsModel(modelType = 'middle')
    interface Middle extends Model {
        String getLabel()
    }

    def 'import preserves exact wire policy order, bytes, and recomputed identity'() {
        given:
        def kinds = ['zeta', 'alpha', 'middle']
        def module = ModelModule.preservingManifestOrder()
        module.moduleName = 'model-module-wire-order'
        module.addStrongName('synthetic-test-client')
        [Zeta, Alpha, Middle].each { module.addManifest(new ModelManifest(it)) }
        def original = ModelSerializerDefault.serialize(module)
        def knownIdentity = module.uuid

        when:
        def imported = ModelSerializerDefault.deserializeModule(original)
        imported.uuid = null
        def roundTrip = ModelSerializerDefault.serialize(imported)

        then:
        imported.manifests.collect { it.type } == kinds
        imported.getManifest('alpha').modelType == Alpha
        imported.strongNames.toList() == ['synthetic-test-client']
        roundTrip == original
        imported.uuid == knownIdentity
    }
}
