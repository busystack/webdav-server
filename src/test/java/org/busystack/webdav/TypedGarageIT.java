package org.busystack.webdav;

import org.springframework.test.context.TestPropertySource;

@TestPropertySource(properties = {
    "busystack.storage=s3",
    "busystack.s3.endpoint=${GARAGE_ENDPOINT}",
    "busystack.s3.region=garage",
    "busystack.s3.bucket=objects"
})
class TypedGarageIT extends TypedUploadIT {}
