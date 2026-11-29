/**
 * Chat routes — mounted at /api/chat
 * POST /  → OpenRouter travel chatbot
 * Requires login (authMiddleware)
 */
const express = require("express");
const router = express.Router();
const authMiddleware = require("../middleware/authMiddleware");
const { chat } = require("../controllers/chat");

router.post("/", authMiddleware, chat);

module.exports = router;
