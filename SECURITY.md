# Security and local operation

Use the current default branch for security fixes. Include the tested revision when reporting an issue.

## Report privately

Use **Security → Report a vulnerability** if GitHub offers it. Otherwise contact the maintainer privately through the channel on the GitHub profile. Ask for a secure exchange channel before sending evidence. Avoid public issues, raw logs, transaction data and credentials. Include a commit identifier, affected component and a minimal example with synthetic records.

## Data boundaries

This project is a local demonstration. Use synthetic transactions and opaque test identifiers throughout the client, orchestrator, database and scoring service. Never substitute payment card numbers or real customer identifiers. Treat the stored scoring response as a point-in-time result. It does not grant permission to access or change a transaction.

Keep services bound to loopback. Isolate the demonstration network and provision independent, random database and cache secrets outside version control. Do not expose the stack to other tenants or public clients. Before any shared deployment, review identity, authorization, transport security, data retention and backup recovery.

The scorer runs without elevated capabilities and has a read-only root filesystem. It needs no host data volume. Keep model artifacts and external inputs outside the runtime image unless their origin, integrity and handling have been reviewed. Test changes with a synthetic score request and the Java/Python contract suite.
