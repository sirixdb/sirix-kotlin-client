package io.sirix.ktsirix

/** One database on a SirixDB server. */
public class Database(
    public val name: String,
    public val type: DbType,
    private val client: ApiClient,
    private val authManager: AuthenticationManager,
) {
    /** `PUT /{database}` — creating an existing database is a no-op (KC-DB-01). */
    public fun create() {
        client.createDatabase(name, type, authManager.getAccessToken())
    }

    /**
     * `GET /{database}` — the names of this database's resources (KC-DB-02).
     *
     * The endpoint answers `{"resources":[…]}`; a database's own `name` and
     * `type` come from [Sirix.getInfo], which is the listing that reports them.
     */
    public fun listResources(): List<String> = client.listResources(name, authManager.getAccessToken())

    /**
     * `POST /{database}` — bulk-creates one resource per entry of [resources],
     * named after its key (KC-DB-04).
     *
     * Every part must be of this database's type; a name keeps its extension,
     * so `orders.json` becomes the resource `orders.json`.
     */
    public fun createResources(
        resources: Map<String, String>,
        options: CreateOptions = CreateOptions.NONE,
    ) {
        client.createResources(name, type, resources, options, authManager.getAccessToken())
    }

    /** A handle on one resource. Nothing is sent until an operation is called. */
    public fun getResource(resourceName: String): Resource = Resource(name, type, resourceName, client, authManager)

    /**
     * A handle on one JSON resource used as a record store, with JSONiq helpers
     * for inserting, querying and updating records.
     *
     * @param root a JSONiq path suffix selecting the array inside the resource
     *   that holds the records, e.g. `.records`; empty means the resource's own
     *   top level.
     */
    public fun getJsonStore(
        storeName: String,
        root: String = "",
    ): JsonStore {
        require(type == DbType.JSON) { "A JSON store needs a JSON database, but '$name' is ${type.wireName}" }
        return JsonStore(name, type, storeName, root, client, authManager)
    }

    /** `DELETE /{database}` (KC-DB-03). */
    public fun delete() {
        client.deleteDatabase(name, authManager.getAccessToken())
    }
}
