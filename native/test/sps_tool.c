// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Inversa

/*
 * Host test tool for native/patches/h264_sps.h (not part of the APK).
 *
 *   sps_tool fix   <in.h264> <out.h264> [aud]   rewrite every SPS (and optionally append AUDs)
 *   sps_tool strip <in.h264> <out.h264>         write every SPS back without its VUI
 *   sps_tool info  <in.h264>                    describe the first SPS
 *   sps_tool selftest                           emulation prevention round trip on random data
 *
 * The whole file is treated as one buffer; for SPS rewriting that is the same as one access unit
 * at a time. run_sps_test.sh drives it together with ffmpeg.
 */

#include <stdlib.h>

#include "../patches/h264_sps.h"

static uint8_t* slurp(const char* path, size_t* size)
{
	FILE* f = fopen(path, "rb");
	if (!f)
		return NULL;
	fseek(f, 0, SEEK_END);
	*size = (size_t)ftell(f);
	fseek(f, 0, SEEK_SET);
	uint8_t* d = malloc(*size ? *size : 1);
	if (d && fread(d, 1, *size, f) != *size)
	{
		free(d);
		d = NULL;
	}
	fclose(f);
	return d;
}

static int spill(const char* path, const uint8_t* d, size_t size)
{
	FILE* f = fopen(path, "wb");
	if (!f)
		return -1;
	const int ok = fwrite(d, 1, size, f) == size;
	fclose(f);
	return ok ? 0 : -1;
}

/* the strip mode walks NALs itself, since h264_fix_stream only knows the production mode */
static size_t strip_stream(const uint8_t* src, size_t size, uint8_t* out, size_t cap, int* count)
{
	size_t o = 0;
	size_t i = h264_next_start(src, size, 0);
	memcpy(out, src, i);
	o = i;
	while (i < size)
	{
		const size_t nal = i + 3;
		const size_t end = h264_next_start(src, size, nal);
		memcpy(out + o, src + i, 3);
		o += 3;
		sps_info info;
		size_t n = 0;
		if (nal < end && (src[nal] & 0x1f) == 7)
			n = sps_inspect_mode(src + nal, end - nal, &info, out + o, cap - o, SPS_STRIP_VUI);
		if (n)
		{
			o += n;
			(*count)++;
		}
		else
		{
			memcpy(out + o, src + nal, end - nal);
			o += end - nal;
		}
		i = end;
	}
	return o;
}

/* escape must leave no 00 00 0x (x <= 3) behind, and unescape must give the input back */
static int selftest(void)
{
	uint8_t raw[64], esc[128], back[128];
	srand(1);
	for (int round = 0; round < 200000; round++)
	{
		const size_t n = 1 + (size_t)(rand() % 64);
		for (size_t i = 0; i < n; i++)
			raw[i] = (uint8_t)((rand() % 3 == 0) ? 0 : rand() % 5); /* lots of zeros and small values */
		raw[n - 1] |= 0x80; /* an RBSP ends with the stop bit, never with a zero byte */
		const size_t e = sps_escape(raw, n, esc, sizeof(esc));
		for (size_t i = 0; i + 2 < e; i++)
		{
			if (esc[i] == 0 && esc[i + 1] == 0 && esc[i + 2] <= 3 && !(esc[i + 2] == 3))
			{
				fprintf(stderr, "selftest: start code emulation left at %zu\n", i);
				return 1;
			}
		}
		const size_t b = sps_unescape(esc, e, back, sizeof(back));
		if (!e || b != n || memcmp(raw, back, n) != 0)
		{
			fprintf(stderr, "selftest: round trip failed (round %d)\n", round);
			return 1;
		}
	}
	printf("ok   emulation prevention round trip (200000 random payloads)\n");
	return 0;
}

int main(int argc, char** argv)
{
	if (argc == 2 && strcmp(argv[1], "selftest") == 0)
		return selftest();
	if (argc < 3)
	{
		fprintf(stderr, "usage: sps_tool fix|strip|info in [out] [aud]\n");
		return 2;
	}
	size_t size = 0;
	uint8_t* in = slurp(argv[2], &size);
	if (!in)
	{
		fprintf(stderr, "cannot read %s\n", argv[2]);
		return 2;
	}

	const size_t cap = size * 2 + 1024;
	uint8_t* out = malloc(cap);
	sps_info info;
	char text[256];
	int seen = 0;

	if (strcmp(argv[1], "info") == 0)
	{
		h264_fix_stream(in, size, out, cap, 0, 0, &info, &seen);
		if (!seen)
		{
			fprintf(stderr, "no SPS understood\n");
			free(in);
			free(out);
			return 1;
		}
		sps_describe(&info, text, sizeof(text));
		printf("%s\n", text);
		free(in);
		free(out);
		return 0;
	}

	if (argc < 4)
		return 2;

	size_t n = 0;
	if (strcmp(argv[1], "fix") == 0)
	{
		const int aud = (argc > 4) && strcmp(argv[4], "aud") == 0;
		n = h264_fix_stream(in, size, out, cap, 1, aud, &info, &seen);
		if (!n || !seen)
		{
			fprintf(stderr, "rewrite failed (n=%zu seen=%d)\n", n, seen);
			return 1;
		}
		sps_describe(&info, text, sizeof(text));
		printf("original: %s\n", text);
	}
	else if (strcmp(argv[1], "strip") == 0)
	{
		n = strip_stream(in, size, out, cap, &seen);
		if (!seen)
		{
			fprintf(stderr, "strip failed\n");
			return 1;
		}
	}
	else
		return 2;

	if (spill(argv[3], out, n) != 0)
		return 2;
	free(in);
	free(out);
	return 0;
}
