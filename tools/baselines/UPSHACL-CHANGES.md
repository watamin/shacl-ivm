# Changes made to UpSHACL for the comparison

UpSHACL's repository carries no license, so this repository does not redistribute its code or a diff of it. To reproduce the comparison, check out UpSHACL and make these changes by hand:

1. The loader talks to a natively installed Virtuoso 7.2.17 through the local `isql` client (`isql <port> dba dba`) instead of `docker exec <container> isql -U dba -P dba`. Two settings replace `DOCKER_CONTAINER_NAME` and `DATA_DIR_IN_DOCKER`: the path of the `isql` binary and the port (1111).
2. Turtle files are loaded from their host paths instead of paths inside the Docker `/data` volume.

No validation logic was changed. `upshacl_run.py` drives the patched checkout; `upshacl-requirements.txt` lists the Python packages it was run with.
