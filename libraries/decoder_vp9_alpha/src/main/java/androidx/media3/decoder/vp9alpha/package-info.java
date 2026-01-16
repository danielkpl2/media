/*
 * Copyright (C) 2024 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
/**
 * VP9 alpha transparency decoder extension using FFmpeg with libvpx-vp9.
 *
 * <p>This module provides software decoding for VP9 WebM videos with alpha transparency
 * (encoded using WebM BlockAdditional). Unlike the standard decoder_vp9 module which uses
 * raw libvpx, this module uses FFmpeg's libvpx-vp9 decoder which can decode VP9 alpha
 * into YUVA420P format.
 */
@NonNullApi
package androidx.media3.decoder.vp9alpha;

import androidx.media3.common.util.NonNullApi;
