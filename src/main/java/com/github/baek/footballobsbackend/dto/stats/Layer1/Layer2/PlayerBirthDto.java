package com.github.baek.footballobsbackend.dto.stats.Layer1.Layer2;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/** 출생일과 출생지를 함께 전달한다. 출생 국가와 프로필의 국적은 별도 값으로 유지한다. */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class PlayerBirthDto {
    private String date;     // "1992-06-15"
    private String place;
    private String country;
}
