package games.pixscape.studio.service.property;

/** A bounded capture or budget failure. SceneBatch supplies the operation index. */
final class SpriteTemplateFailure extends RuntimeException {
    SpriteTemplateFailure(String reason) {
        super(reason);
    }
}
