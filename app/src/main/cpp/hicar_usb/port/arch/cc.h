#pragma once
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#ifdef __cplusplus
extern "C" {
#endif
uint32_t hicar_random(void);
#ifdef __cplusplus
}
#endif
#define LWIP_RAND() hicar_random()
#define LWIP_PLATFORM_DIAG(x) do { fprintf(stderr, "lwIP: "); printf x; } while (0)
#define LWIP_PLATFORM_ASSERT(x) do { fprintf(stderr, "lwIP assertion: %s (%s:%d)\n", x, __FILE__, __LINE__); abort(); } while (0)
