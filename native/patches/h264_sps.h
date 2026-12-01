/*
 * BoxToRDP: reads an H.264 sequence parameter set and, on request, writes it back declaring that
 * frames are never reordered.
 *
 * Why: a decoder may keep each frame for a while in case a later one has to be shown before it.
 * Windows' remote desktop stream never reorders, but nothing in its SPS may say so. The place to
 * say it is the VUI bitstream restriction (max_num_reorder_frames = 0). On the Amlogic S905X5M
 * every frame was measured to spend ~47 ms in the decoder, even nearly empty ones (TASARIM.md 6m).
 *
 * Header only, so the MediaCodec backend and the host test (native/test/) share one copy.
 * Syntax references are to ITU-T H.264, 7.3.2.1.1 (SPS) and E.1.1 (VUI).
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 * Copyright (C) 2026 Inversa
 */

#ifndef BOXTORDP_H264_SPS_H
#define BOXTORDP_H264_SPS_H

#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>

#define SPS_MAX_BYTES 512

typedef struct
{
	int profile_idc;
	int level_idc;
	int chroma_format_idc;
	int poc_type;
	int max_num_ref_frames;
	int frame_mbs_only;
	int width_mbs;
	int height_map_units;
	int vui_present;
	int timing_present;
	int hrd_present;
	int restriction_present;
	int max_num_reorder_frames;  /* -1 when the stream does not say */
	int max_dec_frame_buffering; /* -1 when the stream does not say */
} sps_info;

typedef struct
{
	const uint8_t* data;
	size_t size;
	size_t bit;
	int error;
} sps_reader;

typedef struct
{
	uint8_t* data;
	size_t size;
	size_t bit;
	int error;
} sps_writer;

static uint32_t sps_read_bits(sps_reader* r, int n)
{
	uint32_t v = 0;
	for (int i = 0; i < n; i++)
	{
		if (r->bit >= r->size * 8u)
		{
			r->error = 1;
			return 0;
		}
		v = (v << 1) | ((r->data[r->bit >> 3] >> (7 - (r->bit & 7))) & 1u);
		r->bit++;
	}
	return v;
}

static uint32_t sps_read_ue(sps_reader* r)
{
	int zeros = 0;
	while (!r->error && sps_read_bits(r, 1) == 0)
	{
		if (++zeros > 31)
		{
			r->error = 1;
			return 0;
		}
	}
	if (r->error)
		return 0;
	return ((1u << zeros) - 1u) + sps_read_bits(r, zeros);
}

static int32_t sps_read_se(sps_reader* r)
{
	const uint32_t k = sps_read_ue(r);
	return (k & 1u) ? (int32_t)((k + 1u) / 2u) : -(int32_t)(k / 2u);
}

/* w may be NULL: then only reading happens */
static void sps_write_bits(sps_writer* w, uint32_t v, int n)
{
	if (!w)
		return;
	for (int i = n - 1; i >= 0; i--)
	{
		if (w->bit >= w->size * 8u)
		{
			w->error = 1;
			return;
		}
		uint8_t* byte = &w->data[w->bit >> 3];
		const uint8_t mask = (uint8_t)(0x80u >> (w->bit & 7));
		if ((v >> i) & 1u)
			*byte |= mask;
		else
			*byte &= (uint8_t)~mask;
		w->bit++;
	}
}

static void sps_write_ue(sps_writer* w, uint32_t v)
{
	const uint64_t code = (uint64_t)v + 1u;
	int len = 0;
	while ((code >> len) > 1u)
		len++;
	sps_write_bits(w, 0, len);
	sps_write_bits(w, (uint32_t)code, len + 1);
}

static void sps_write_se(sps_writer* w, int32_t v)
{
	sps_write_ue(w, v > 0 ? (uint32_t)(2 * v - 1) : (uint32_t)(-2 * (int64_t)v));
}

/* Read a field and write it back unchanged. Exp-Golomb codes are canonical, so re-encoding the
 * value gives the same bits. */
static uint32_t sps_copy_bits(sps_reader* r, sps_writer* w, int n)
{
	const uint32_t v = sps_read_bits(r, n);
	sps_write_bits(w, v, n);
	return v;
}

static uint32_t sps_copy_ue(sps_reader* r, sps_writer* w)
{
	const uint32_t v = sps_read_ue(r);
	sps_write_ue(w, v);
	return v;
}

static int32_t sps_copy_se(sps_reader* r, sps_writer* w)
{
	const int32_t v = sps_read_se(r);
	sps_write_se(w, v);
	return v;
}

static void sps_copy_scaling_list(sps_reader* r, sps_writer* w, int size)
{
	int last = 8;
	int next = 8;
	for (int j = 0; j < size && !r->error; j++)
	{
		if (next != 0)
		{
			const int32_t delta = sps_copy_se(r, w);
			next = (last + delta + 256) % 256;
		}
		last = (next == 0) ? last : next;
	}
}

static void sps_copy_hrd(sps_reader* r, sps_writer* w)
{
	const uint32_t cpbCount = sps_copy_ue(r, w) + 1u;
	sps_copy_bits(r, w, 4); /* bit_rate_scale */
	sps_copy_bits(r, w, 4); /* cpb_size_scale */
	for (uint32_t i = 0; i < cpbCount && i < 32 && !r->error; i++)
	{
		sps_copy_ue(r, w); /* bit_rate_value_minus1 */
		sps_copy_ue(r, w); /* cpb_size_value_minus1 */
		sps_copy_bits(r, w, 1); /* cbr_flag */
	}
	if (cpbCount > 32)
		r->error = 1;
	sps_copy_bits(r, w, 5); /* initial_cpb_removal_delay_length_minus1 */
	sps_copy_bits(r, w, 5); /* cpb_removal_delay_length_minus1 */
	sps_copy_bits(r, w, 5); /* dpb_output_delay_length_minus1 */
	sps_copy_bits(r, w, 5); /* time_offset_length */
}

/* The restriction we declare: nothing is reordered, and the decoder needs to hold no more than
 * the reference frames it is told about anyway. */
static void sps_write_restriction(sps_writer* w, const sps_info* info)
{
	const int buffering = info->max_num_ref_frames > 0 ? info->max_num_ref_frames : 1;
	sps_write_bits(w, 1, 1); /* motion_vectors_over_pic_boundaries_flag (the inferred value) */
	sps_write_ue(w, 2);      /* max_bytes_per_pic_denom (inferred value) */
	sps_write_ue(w, 1);      /* max_bits_per_mb_denom (inferred value) */
	sps_write_ue(w, 15);     /* log2_max_mv_length_horizontal: valid in every edition */
	sps_write_ue(w, 15);     /* log2_max_mv_length_vertical */
	sps_write_ue(w, 0);      /* max_num_reorder_frames */
	sps_write_ue(w, (uint32_t)buffering); /* max_dec_frame_buffering */
}

#define SPS_RESTRICT 0
#define SPS_STRIP_VUI 1 /* for the host test: makes the "SPS without VUI" case out of a real one */

/*
 * Parses the SPS payload (RBSP, after the NAL header byte, emulation prevention removed).
 * With w != NULL the SPS is written to w with the bitstream restriction declared (added, or
 * replacing the one that was there), followed by the RBSP trailing bits.
 * Returns 0 on success, -1 if the SPS could not be understood (w must then not be used).
 */
static int sps_parse_mode(const uint8_t* rbsp, size_t size, sps_info* info, sps_writer* w,
                          int mode)
{
	sps_reader rd = { rbsp, size, 0, 0 };
	sps_reader* r = &rd;

	memset(info, 0, sizeof(*info));
	info->chroma_format_idc = 1;
	info->max_num_reorder_frames = -1;
	info->max_dec_frame_buffering = -1;

	info->profile_idc = (int)sps_copy_bits(r, w, 8);
	sps_copy_bits(r, w, 8); /* constraint flags + reserved */
	info->level_idc = (int)sps_copy_bits(r, w, 8);
	sps_copy_ue(r, w); /* seq_parameter_set_id */

	switch (info->profile_idc)
	{
		case 100: case 110: case 122: case 244: case 44: case 83: case 86:
		case 118: case 128: case 138: case 139: case 134: case 135:
		{
			info->chroma_format_idc = (int)sps_copy_ue(r, w);
			if (info->chroma_format_idc == 3)
				sps_copy_bits(r, w, 1); /* separate_colour_plane_flag */
			sps_copy_ue(r, w);          /* bit_depth_luma_minus8 */
			sps_copy_ue(r, w);          /* bit_depth_chroma_minus8 */
			sps_copy_bits(r, w, 1);     /* qpprime_y_zero_transform_bypass_flag */
			if (sps_copy_bits(r, w, 1)) /* seq_scaling_matrix_present_flag */
			{
				const int lists = (info->chroma_format_idc != 3) ? 8 : 12;
				for (int i = 0; i < lists && !r->error; i++)
				{
					if (sps_copy_bits(r, w, 1))
						sps_copy_scaling_list(r, w, i < 6 ? 16 : 64);
				}
			}
			break;
		}
		default:
			break;
	}

	sps_copy_ue(r, w); /* log2_max_frame_num_minus4 */
	info->poc_type = (int)sps_copy_ue(r, w);
	if (info->poc_type == 0)
		sps_copy_ue(r, w); /* log2_max_pic_order_cnt_lsb_minus4 */
	else if (info->poc_type == 1)
	{
		sps_copy_bits(r, w, 1); /* delta_pic_order_always_zero_flag */
		sps_copy_se(r, w);      /* offset_for_non_ref_pic */
		sps_copy_se(r, w);      /* offset_for_top_to_bottom_field */
		const uint32_t cycle = sps_copy_ue(r, w);
		if (cycle > 255)
			r->error = 1;
		for (uint32_t i = 0; i < cycle && !r->error; i++)
			sps_copy_se(r, w); /* offset_for_ref_frame */
	}
	else if (info->poc_type != 2)
		r->error = 1;

	info->max_num_ref_frames = (int)sps_copy_ue(r, w);
	sps_copy_bits(r, w, 1); /* gaps_in_frame_num_value_allowed_flag */
	info->width_mbs = (int)sps_copy_ue(r, w) + 1;
	info->height_map_units = (int)sps_copy_ue(r, w) + 1;
	info->frame_mbs_only = (int)sps_copy_bits(r, w, 1);
	if (!info->frame_mbs_only)
		sps_copy_bits(r, w, 1); /* mb_adaptive_frame_field_flag */
	sps_copy_bits(r, w, 1);     /* direct_8x8_inference_flag */
	if (sps_copy_bits(r, w, 1)) /* frame_cropping_flag */
	{
		for (int i = 0; i < 4; i++)
			sps_copy_ue(r, w);
	}

	if (r->error)
		return -1;

	/* From here on the VUI is copied only if it was there; ours is written either way. */
	info->vui_present = (int)sps_read_bits(r, 1);
	sps_write_bits(w, mode == SPS_STRIP_VUI ? 0 : 1, 1);
	sps_writer* const outer = w;
	if (mode == SPS_STRIP_VUI)
		w = NULL;

	if (!info->vui_present)
	{
		sps_write_bits(w, 0, 1); /* aspect_ratio_info_present_flag */
		sps_write_bits(w, 0, 1); /* overscan_info_present_flag */
		sps_write_bits(w, 0, 1); /* video_signal_type_present_flag */
		sps_write_bits(w, 0, 1); /* chroma_loc_info_present_flag */
		sps_write_bits(w, 0, 1); /* timing_info_present_flag */
		sps_write_bits(w, 0, 1); /* nal_hrd_parameters_present_flag */
		sps_write_bits(w, 0, 1); /* vcl_hrd_parameters_present_flag */
		sps_write_bits(w, 0, 1); /* pic_struct_present_flag */
	}
	else
	{
		if (sps_copy_bits(r, w, 1)) /* aspect_ratio_info_present_flag */
		{
			if (sps_copy_bits(r, w, 8) == 255) /* aspect_ratio_idc == Extended_SAR */
			{
				sps_copy_bits(r, w, 16);
				sps_copy_bits(r, w, 16);
			}
		}
		if (sps_copy_bits(r, w, 1)) /* overscan_info_present_flag */
			sps_copy_bits(r, w, 1);
		if (sps_copy_bits(r, w, 1)) /* video_signal_type_present_flag */
		{
			sps_copy_bits(r, w, 3); /* video_format */
			sps_copy_bits(r, w, 1); /* video_full_range_flag */
			if (sps_copy_bits(r, w, 1)) /* colour_description_present_flag */
				sps_copy_bits(r, w, 24);
		}
		if (sps_copy_bits(r, w, 1)) /* chroma_loc_info_present_flag */
		{
			sps_copy_ue(r, w);
			sps_copy_ue(r, w);
		}
		info->timing_present = (int)sps_copy_bits(r, w, 1);
		if (info->timing_present)
		{
			sps_copy_bits(r, w, 32); /* num_units_in_tick */
			sps_copy_bits(r, w, 32); /* time_scale */
			sps_copy_bits(r, w, 1);  /* fixed_frame_rate_flag */
		}
		const uint32_t nalHrd = sps_copy_bits(r, w, 1);
		if (nalHrd)
			sps_copy_hrd(r, w);
		const uint32_t vclHrd = sps_copy_bits(r, w, 1);
		if (vclHrd)
			sps_copy_hrd(r, w);
		info->hrd_present = (int)(nalHrd || vclHrd);
		if (info->hrd_present)
			sps_copy_bits(r, w, 1); /* low_delay_hrd_flag */
		sps_copy_bits(r, w, 1);     /* pic_struct_present_flag */

		info->restriction_present = (int)sps_read_bits(r, 1);
		if (info->restriction_present)
		{
			sps_read_bits(r, 1); /* motion_vectors_over_pic_boundaries_flag */
			sps_read_ue(r);      /* max_bytes_per_pic_denom */
			sps_read_ue(r);      /* max_bits_per_mb_denom */
			sps_read_ue(r);      /* log2_max_mv_length_horizontal */
			sps_read_ue(r);      /* log2_max_mv_length_vertical */
			info->max_num_reorder_frames = (int)sps_read_ue(r);
			info->max_dec_frame_buffering = (int)sps_read_ue(r);
		}
	}

	if (r->error)
		return -1;

	/* What follows must be the RBSP trailing bits: a one, then zeros to the byte boundary. */
	if (sps_read_bits(r, 1) != 1 || r->error)
		return -1;

	sps_write_bits(w, 1, 1); /* bitstream_restriction_flag */
	sps_write_restriction(w, info);
	w = outer;
	sps_write_bits(w, 1, 1); /* rbsp_stop_one_bit */
	if (w)
	{
		while (w->bit & 7)
			sps_write_bits(w, 0, 1);
		if (w->error)
			return -1;
	}
	return 0;
}

static int sps_parse(const uint8_t* rbsp, size_t size, sps_info* info, sps_writer* w)
{
	return sps_parse_mode(rbsp, size, info, w, SPS_RESTRICT);
}

/* Removes emulation prevention bytes (00 00 03 -> 00 00). Returns the RBSP size, or 0 if it does
 * not fit. */
static size_t sps_unescape(const uint8_t* src, size_t size, uint8_t* dst, size_t cap)
{
	size_t n = 0;
	int zeros = 0;
	for (size_t i = 0; i < size; i++)
	{
		if (zeros >= 2 && src[i] == 3)
		{
			zeros = 0;
			continue;
		}
		if (n >= cap)
			return 0;
		dst[n++] = src[i];
		zeros = (src[i] == 0) ? zeros + 1 : 0;
	}
	return n;
}

/* Inserts emulation prevention bytes. Returns the escaped size, or 0 if it does not fit. */
static size_t sps_escape(const uint8_t* src, size_t size, uint8_t* dst, size_t cap)
{
	size_t n = 0;
	int zeros = 0;
	for (size_t i = 0; i < size; i++)
	{
		if (zeros >= 2 && src[i] <= 3)
		{
			if (n >= cap)
				return 0;
			dst[n++] = 3;
			zeros = 0;
		}
		if (n >= cap)
			return 0;
		dst[n++] = src[i];
		zeros = (src[i] == 0) ? zeros + 1 : 0;
	}
	return n;
}

/*
 * nal: a whole SPS NAL unit as it appears in the stream (header byte included, escaped, no start
 * code). With out != NULL the rewritten NAL is stored there.
 * Returns the size written to out (or 1 when out is NULL and the SPS was understood), 0 on
 * failure - the caller then passes the original through untouched.
 */
static size_t sps_inspect_mode(const uint8_t* nal, size_t size, sps_info* info, uint8_t* out,
                               size_t cap, int mode)
{
	uint8_t rbsp[SPS_MAX_BYTES];
	uint8_t rewritten[SPS_MAX_BYTES + 16];

	if (size < 2 || (nal[0] & 0x1f) != 7)
		return 0;
	const size_t rbspSize = sps_unescape(nal + 1, size - 1, rbsp, sizeof(rbsp));
	if (rbspSize == 0)
		return 0;

	if (!out)
		return sps_parse(rbsp, rbspSize, info, NULL) == 0 ? 1 : 0;

	memset(rewritten, 0, sizeof(rewritten));
	sps_writer w = { rewritten, sizeof(rewritten), 0, 0 };
	if (sps_parse_mode(rbsp, rbspSize, info, &w, mode) != 0)
		return 0;
	if (cap < 1)
		return 0;
	out[0] = nal[0];
	const size_t escaped = sps_escape(rewritten, w.bit / 8u, out + 1, cap - 1);
	return escaped ? escaped + 1 : 0;
}

static size_t sps_inspect(const uint8_t* nal, size_t size, sps_info* info, uint8_t* out, size_t cap)
{
	return sps_inspect_mode(nal, size, info, out, cap, SPS_RESTRICT);
}

static void sps_describe(const sps_info* s, char* buf, size_t cap)
{
	snprintf(buf, cap,
	         "profile %d level %d chroma %d poc_type %d ref_frames %d %dx%d mbs%s vui=%d timing=%d "
	         "hrd=%d restriction=%d reorder=%d dec_buffering=%d",
	         s->profile_idc, s->level_idc, s->chroma_format_idc, s->poc_type, s->max_num_ref_frames,
	         s->width_mbs, s->height_map_units, s->frame_mbs_only ? "" : " (fields)",
	         s->vui_present, s->timing_present, s->hrd_present, s->restriction_present,
	         s->max_num_reorder_frames, s->max_dec_frame_buffering);
}

/* Index of the next "00 00 01" start code at or after from, or size. */
static size_t h264_next_start(const uint8_t* d, size_t size, size_t from)
{
	for (size_t i = from; i + 2 < size; i++)
	{
		if (d[i] == 0 && d[i + 1] == 0 && d[i + 2] == 1)
			return i;
	}
	return size;
}

/*
 * Copies one Annex B access unit to out. SPS NAL units are rewritten when fixSps is set, and
 * otherwise only read into *info; *spsSeen is set when one was understood. With fixAud an access
 * unit delimiter is appended, which tells a decoder that waits for the start of the next picture
 * that this one is complete.
 * Returns the number of bytes written, 0 if out is too small.
 */
static size_t h264_fix_stream(const uint8_t* src, size_t size, uint8_t* out, size_t cap,
                              int fixSps, int fixAud, sps_info* info, int* spsSeen)
{
	static const uint8_t aud[] = { 0, 0, 0, 1, 0x09, 0xF0 };
	size_t o = 0;

#define H264_FIX_COPY(p, n)                 \
	do                                      \
	{                                       \
		if ((n) > cap - o)                  \
			return 0;                       \
		memcpy(out + o, (p), (n));          \
		o += (n);                           \
	} while (0)

	size_t i = h264_next_start(src, size, 0);
	H264_FIX_COPY(src, i);
	while (i < size)
	{
		const size_t nal = i + 3;
		const size_t end = h264_next_start(src, size, nal);
		H264_FIX_COPY(src + i, 3);
		if (nal < end && (src[nal] & 0x1f) == 7)
		{
			if (fixSps)
			{
				const size_t n = sps_inspect(src + nal, end - nal, info, out + o, cap - o);
				if (n)
				{
					o += n;
					*spsSeen = 1;
				}
				else
					H264_FIX_COPY(src + nal, end - nal);
			}
			else
			{
				if (sps_inspect(src + nal, end - nal, info, NULL, 0))
					*spsSeen = 1;
				H264_FIX_COPY(src + nal, end - nal);
			}
		}
		else
			H264_FIX_COPY(src + nal, end - nal);
		i = end;
	}
	if (fixAud)
		H264_FIX_COPY(aud, sizeof(aud));
#undef H264_FIX_COPY
	return o;
}

#endif
