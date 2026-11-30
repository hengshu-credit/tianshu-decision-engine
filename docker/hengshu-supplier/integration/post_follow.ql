post_follow_action = "不启动贷后复核";
if (post_review_days != null && post_review_days > 0) {
    if (post_follow_score >= 60) {
        post_follow_action = "重点复核";
    } else {
        post_follow_action = "常规复核";
    }
}
_result = {"post_follow_action": post_follow_action};
_result
